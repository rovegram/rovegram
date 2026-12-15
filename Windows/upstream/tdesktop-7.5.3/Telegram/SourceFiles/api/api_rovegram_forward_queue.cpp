#include "api/api_rovegram_forward_queue.h"
#include "core/rovegram_settings.h"
#include "data/data_session.h"
#include "main/main_session.h"
#include "main/main_account.h"
#include "mtproto/mtp_instance.h"
#include <QtCore/QRegularExpression>
#include <QtCore/QPointer>

namespace Rovegram {
ForwardQueue::ForwardQueue(not_null<Main::Session*> session) : _session(session) {
	_timer.setSingleShot(true);
	session->account().sessionChanges() | rpl::on_next([=](Main::Session *current) { if (current != session) cancel(); }, _lifetime);
	QObject::connect(&_timer, &QTimer::timeout, this, [=] { next(); });
	_status = Text(u"暂无批量转发任务", u"No batch forwarding tasks");
}
ForwardQueue::~ForwardQueue() { cancel(); }
rpl::producer<QString> ForwardQueue::status() const { return _status.value(); }
rpl::producer<bool> ForwardQueue::activeValue() const { return _active.value(); }
void ForwardQueue::enqueue(not_null<History*> history, FullReplyTo replyTo, uint64 randomId,
		Fn<Data::Histories::PreparedMessage(not_null<History*>, FullReplyTo)> build,
		Fn<void(const MTPUpdates&, const MTP::Response&)> done,
		Fn<void(const MTP::Error&, const MTP::Response&)> fail) {
	const auto start = _queue.empty();
	if (start) { _completed = _total = _attempt = 0; }
	_queue.push_back({ history, replyTo, randomId, std::move(build), std::move(done), std::move(fail) });
	++_total;
	updateStatus();
	if (start) _timer.start(0);
}
void ForwardQueue::updateStatus() {
	_active = !_queue.empty();
	_status = (_queue.empty() ? Text(u"转发完成，批次：", u"Forwarding complete, batches: ")
		: Text(u"批量转发进度：", u"Batch forwarding progress: "))
		+ QString::number(_completed) + u" / "_q + QString::number(_total);
}
void ForwardQueue::cancel() {
	++_generation;
	_timer.stop();
	if (_request) _session->data().histories().cancelRequest(base::take(_request));
	_queue.clear();
	_active = false;
	_status = Text(u"已停止后续转发；已完成批次：", u"Further forwarding stopped; completed batches: ")
		+ QString::number(_completed) + u" / "_q + QString::number(_total);
}
void ForwardQueue::next() {
	if (_queue.empty() || _request) return;
	const auto &batch = _queue.front();
	_request = _session->data().histories().sendPreparedMessage(
		batch.history, batch.replyTo, batch.randomId, batch.build,
		[=, guard = QPointer<ForwardQueue>(this), generation = _generation](const MTPUpdates &result, const MTP::Response &response) {
			if (!guard || generation != _generation || _queue.empty()) return;
			_request = 0;
			_attempt = 0;
			auto batch = std::move(_queue.front());
			_queue.pop_front();
			++_completed;
			updateStatus();
			_timer.start(Get(Option::ForwardInterval));
			batch.done(result, response);
		},
		[=, guard = QPointer<ForwardQueue>(this), generation = _generation](const MTP::Error &error, const MTP::Response &response) {
			if (!guard || generation != _generation || _queue.empty()) return;
			_request = 0;
			const auto flood = QRegularExpression(u"^(?:FLOOD(?:_PREMIUM)?|SLOWMODE)_WAIT_(\\d+)$"_q).match(error.type());
			if (flood.hasMatch()) {
				const auto seconds = std::max(1, flood.captured(1).toInt());
				_status = Text(u"Telegram 要求等待，秒数：", u"Telegram requested a wait, seconds: ") + QString::number(seconds);
				_timer.start(std::chrono::seconds(seconds));
			} else if ((error.code() >= 500 || error.code() < 0) && ++_attempt <= Get(Option::ForwardRetries)) {
				_status = Text(u"转发重试：", u"Forward retry: ") + QString::number(_attempt);
				_timer.start(std::min(30000, 1000 << _attempt));
			} else {
				auto failed = std::move(_queue.front().fail);
				_queue.clear();
				_active = false;
				_status = Text(u"转发停止：", u"Forwarding stopped: ") + error.type()
					+ Text(u"；已完成批次：", u"; completed batches: ") + QString::number(_completed);
				failed(error, response);
			}
		}, true);
	if (!_request && !_queue.empty()) {
		_queue.clear();
		_active = false;
		_status = Text(u"转发停止：目标话题已不可用。", u"Forwarding stopped: the destination topic is no longer available.");
	}
}
} // namespace Rovegram
