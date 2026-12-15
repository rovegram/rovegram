#include "api/api_rovegram_chat_job.h"

#include "apiwrap.h"
#include "core/rovegram_settings.h"
#include "data/data_channel.h"
#include "data/data_peer.h"
#include "data/rovegram_message_identity.h"
#include "data/data_session.h"
#include "data/data_user.h"
#include "history/history_item.h"
#include "main/main_session.h"
#include "main/main_account.h"
#include <QtCore/QDateTime>
#include <QtCore/QRegularExpression>
#include <QtCore/QPointer>

namespace Rovegram {
bool CanExportChatText(not_null<PeerData*> peer) {
	// This job reads server history itself; availability must not depend on
	// the main history cache (Saved Messages can use a separate sublist).
	if (peer->isRepliesChat() || peer->isVerifyCodes() || !peer->allowsForwarding()) {
		return false;
	}
	const auto channel = peer->asChannel();
	return !channel || channel->amIn() || !channel->invitePeekExpires();
}
ChatJob::ChatJob(not_null<PeerData*> peer, ChatFilter filter, QString path)
: _peer(peer), _filter(std::move(filter)), _path(std::move(path)), _api(std::make_unique<MTP::Sender>(&peer->session().mtp())) {
	_timer.setSingleShot(true);
	peer->session().account().sessionChanges() | rpl::on_next([=, expected = &peer->session()](Main::Session *current) {
		if (current != expected) { cancel(); _api.reset(); }
	}, _lifetime);
}
ChatJob::~ChatJob() { cancel(); }
rpl::producer<QString> ChatJob::status() const { return _status.value(); }
bool ChatJob::canDeletePreview() const { return _ready && !_active && !_ids.empty(); }
int ChatJob::previewCount() const { return int(_ids.size()); }
QString ChatJob::previewText() const { return _examples.join(u"\n"_q); }
void ChatJob::cancel() {
	_active = false;
	_ready = false;
	_timer.stop();
	if (_api) _api->request(base::take(_request)).cancel();
	if (_output) { _output->cancelWriting(); _output.reset(); }
}
void ChatJob::error(QString message) {
	cancel();
	_status = std::move(message);
}
void ChatJob::start() {
	if (!_api || _active || _scanned) return;
	_active = true;
	if (!_path.isEmpty()) {
		if (!CanExportChatText(_peer)) {
			error(Text(u"此聊天不允许导出。", u"Export is not allowed in this chat."));
			return;
		}
		_html = _path.endsWith(u".html"_q, Qt::CaseInsensitive);
		_output = std::make_unique<QSaveFile>(_path);
		if (!_output->open(QIODevice::WriteOnly)) {
			error(Text(u"无法创建导出文件。", u"Could not create the export file."));
			return;
		}
		const auto title = _peer->name() + Text(u" · 文本导出（从新到旧，媒体仅标记）", u" · Text export (newest first, media markers only)");
		const auto header = _html ? u"<!doctype html><meta charset=\"utf-8\"><title>"_q
			+ title.toHtmlEscaped() + u"</title><style>body{font:16px system-ui;max-width:900px;margin:32px auto;padding:16px}article{border-bottom:1px solid #ccc;padding:12px}pre{white-space:pre-wrap;overflow-wrap:anywhere}</style><h1>"_q
			+ title.toHtmlEscaped() + u"</h1>\n"_q : title + u"\n\n"_q;
		const auto bytes = header.toUtf8();
		if (_output->write(bytes) != bytes.size()) { error(Text(u"写入失败", u"Write failed")); return; }
	}
	fetch();
}
void ChatJob::fetch() {
	if (!_active) return;
	if (_output && !CanExportChatText(_peer)) { error(Text(u"此聊天不允许导出。", u"Export is not allowed in this chat.")); return; }
	_status = Text(u"正在读取消息：", u"Reading messages: ") + QString::number(_scanned)
		+ Text(u"，匹配：", u", matched: ") + QString::number(_matched);
	_request = _api->request(MTPmessages_GetHistory(
		_peer->input(), MTP_int(_offset), MTP_int(0), MTP_int(0),
		MTP_int(100), MTP_int(0), MTP_int(0), MTP_long(0)
	)).done([=](const MTPmessages_Messages &result) {
		_request = 0;
		_attempt = 0;
		page(result);
	}).fail([=](const MTP::Error &error) {
		failed(error, [=] { fetch(); });
	}).handleAllErrors().send();
}
void ChatJob::page(const MTPmessages_Messages &result) {
	const auto list = result.match([&](const MTPDmessages_messagesNotModified &) {
		return (const QVector<MTPMessage>*)nullptr;
	}, [&](const auto &data) {
		return &data.vmessages().v;
	});
	if (!list || list->empty()) { finishScan(); return; }
	auto oldest = _offset ? _offset : std::numeric_limits<int>::max();
	auto pastStart = false;
	for (const auto &message : *list) {
		message.match([&](const MTPDmessage &data) {
			oldest = std::min(oldest, data.vid().v);
			++_scanned;
			const auto date = data.vdate().v;
			if (date < _filter.from) { pastStart = true; return; }
			if (date > _filter.till) return;
			const auto media = data.vmedia();
			const auto mediaType = media ? media->type() : mtpc_messageMediaEmpty;
			const auto type = (mediaType == mtpc_messageMediaEmpty || mediaType == mtpc_messageMediaWebPage)
				? 1 : mediaType == mtpc_messageMediaPoll ? 4
				: (mediaType == mtpc_messageMediaPhoto || mediaType == mtpc_messageMediaDocument) ? 2 : 8;
			const auto text = qs(data.vmessage());
			if (!(_filter.types & type) || (!_filter.contains.isEmpty()
				&& !text.contains(_filter.contains, Qt::CaseInsensitive))) return;
			const auto explicitSender = data.vfrom_id() ? peerFromMTP(*data.vfrom_id()) : PeerId();
			const auto own = IsOwnMessage({
				.hasSender = bool(data.vfrom_id()),
				.senderIsSelf = explicitSender == _peer->session().userPeerId(),
				.channel = _peer->isChannel(),
				.outgoing = data.is_out(),
				.savedMessages = _peer->isSelf(),
			});
			const auto sender = explicitSender ? explicitSender : own ? _peer->session().userPeerId()
				: _peer->isUser() ? _peer->id : PeerId();
			if (!_output && !own) return;
			if (!_output && _ids.size() >= 20000) return;
			++_matched;
			const auto stamp = QDateTime::fromSecsSinceEpoch(date).toString(Qt::ISODate);
			const auto marker = type == 2 ? Text(u"[媒体文件]", u"[Media file]")
				: type == 4 ? Text(u"[投票]", u"[Poll]") : type == 8 ? Text(u"[其他内容]", u"[Other content]") : QString();
			if (_output) {
				const auto heading = stamp + u" · ID "_q + QString::number(data.vid().v)
					+ u" · "_q + (sender ? QString::number(sender.value) : Text(u"未知发送者", u"Unknown sender"));
				const auto body = text + (marker.isEmpty() ? QString() : '\n' + marker);
				const auto chunk = _html ? u"<article><small>"_q + heading.toHtmlEscaped()
					+ u"</small><pre>"_q + body.toHtmlEscaped() + u"</pre></article>\n"_q
					: heading + '\n' + body + u"\n\n"_q;
				const auto bytes = chunk.toUtf8();
				if (_output->write(bytes) != bytes.size()) { error(Text(u"写入失败", u"Write failed")); return; }
			} else {
				_ids.push_back(MTP_int(data.vid().v));
				if (_examples.size() < 5) _examples.push_back(stamp + u" · "_q + (text + marker).left(120));
			}
		}, [&](const auto &data) {
			oldest = std::min(oldest, data.vid().v);
			++_scanned;
		});
		if (!_active) return;
	}
	if (pastStart || oldest <= 0 || oldest == _offset || (!_output && _ids.size() >= 20000)) {
		finishScan();
	} else {
		_offset = oldest;
		_timer.disconnect();
		QObject::connect(&_timer, &QTimer::timeout, this, [=] { fetch(); });
		_timer.start(400);
	}
}
void ChatJob::finishScan() {
	_active = false;
	if (_output) {
		if (!_output->commit()) { error(Text(u"无法保存导出文件。", u"Could not save the export file.")); return; }
		_output.reset();
		_status = Text(u"导出完成，消息数：", u"Export complete, messages: ") + QString::number(_matched) + '\n' + _path;
	} else {
		_ready = true;
		_status = Text(u"预览完成，可删除自己发送的消息：", u"Preview ready, your messages to delete: ") + QString::number(_ids.size())
			+ (_ids.size() >= 20000 ? Text(u"\n本次最多处理最近 20,000 条匹配消息。", u"\nThis run is limited to the latest 20,000 matches.") : QString())
			+ u"\n\n"_q + previewText();
	}
}
void ChatJob::deletePreviewed() {
	if (!canDeletePreview()) return;
	_ready = false;
	_active = true;
	deleteNext();
}
void ChatJob::deleteNext() {
	if (!_active) return;
	if (_deleted == _ids.size()) {
		_active = false;
		_status = Text(u"删除完成：", u"Deletion complete: ") + QString::number(_deleted);
		return;
	}
	const auto batch = _ids.mid(_deleted, 100);
	_status = Text(u"正在删除：", u"Deleting: ") + QString::number(_deleted) + u" / "_q + QString::number(_ids.size());
	const auto done = [=](const MTPmessages_AffectedMessages &result) {
		_request = 0;
		_attempt = 0;
		_peer->session().api().applyAffectedMessages(_peer, result);
		for (const auto id : batch) {
			if (const auto item = _peer->owner().message(_peer, MsgId(id.v))) item->destroy();
		}
		_deleted += batch.size();
		_timer.disconnect();
		QObject::connect(&_timer, &QTimer::timeout, this, [=] { deleteNext(); });
		_timer.start(800);
	};
	const auto fail = [=](const MTP::Error &error) { failed(error, [=] { deleteNext(); }); };
	if (const auto channel = _peer->asChannel()) {
		_request = _api->request(MTPchannels_DeleteMessages(channel->inputChannel(), MTP_vector<MTPint>(batch)))
			.done(done).fail(fail).handleAllErrors().send();
	} else {
		_request = _api->request(MTPmessages_DeleteMessages(MTP_flags(MTPmessages_DeleteMessages::Flag::f_revoke), MTP_vector<MTPint>(batch)))
			.done(done).fail(fail).handleAllErrors().send();
	}
}
void ChatJob::failed(const MTP::Error &failure, Fn<void()> retry) {
	_request = 0;
	const auto flood = QRegularExpression(u"^FLOOD(?:_PREMIUM)?_WAIT_(\\d+)$"_q).match(failure.type());
	if (flood.hasMatch() || (failure.code() >= 500 && ++_attempt <= 3)) {
		const auto seconds = flood.hasMatch() ? std::max(1, flood.captured(1).toInt()) : (2 << _attempt);
		_status = Text(u"服务端要求等待，秒数：", u"Waiting before retry, seconds: ") + QString::number(seconds);
		_timer.disconnect();
		QObject::connect(&_timer, &QTimer::timeout, this, std::move(retry));
		_timer.start(std::chrono::seconds(seconds));
	} else {
		error(Text(u"任务停止：", u"Task stopped: ") + failure.type()
			+ Text(u"；已删除条数：", u"; messages already deleted: ") + QString::number(_deleted));
	}
}
} // namespace Rovegram
