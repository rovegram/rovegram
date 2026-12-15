#include "boxes/rovegram_chat_tools.h"

#include "api/api_rovegram_chat_job.h"
#include "base/weak_ptr.h"
#include "core/application.h"
#include "core/file_utilities.h"
#include "core/rovegram_settings.h"
#include "data/data_peer.h"
#include "main/main_session.h"
#include "lang/lang_keys.h"
#include "settings/settings_common.h"
#include "ui/boxes/confirm_box.h"
#include "ui/layers/generic_box.h"
#include "ui/widgets/buttons.h"
#include "ui/widgets/checkbox.h"
#include "ui/widgets/fields/input_field.h"
#include "ui/widgets/labels.h"
#include "window/window_session_controller.h"
#include "styles/style_layers.h"
#include "styles/style_settings.h"
#include "styles/style_menu_icons.h"
#include <QtCore/QDateTime>
#include <QtCore/QDir>

namespace Rovegram {
namespace {
void RunJob(not_null<Window::SessionController*> controller, not_null<PeerData*> peer,
		ChatFilter filter, QString path) {
	controller->show(Box([=](not_null<Ui::GenericBox*> box) {
		const auto job = box->lifetime().make_state<ChatJob>(peer, filter, path);
		box->setTitle(rpl::single(path.isEmpty() ? Text(u"删除自己消息 · 预览", u"Delete my messages · Preview") : Text(u"导出聊天文本", u"Export chat text")));
		box->addRow(object_ptr<Ui::FlatLabel>(box, job->status(), st::boxLabel));
		if (path.isEmpty()) {
			box->addButton(rpl::single(Text(u"确认删除…", u"Confirm deletion…")), [=] {
				if (!job->canDeletePreview()) {
					controller->showToast(Text(u"请等待预览完成；没有匹配消息时不会删除。", u"Wait for the preview. No messages are deleted when there are no matches."));
					return;
				}
				controller->show(Ui::MakeConfirmBox({
					.text = Text(u"即将为所有人删除你发送的消息，数量：", u"Delete your messages for everyone, count: ")
						+ QString::number(job->previewCount()) + u"\n"_q + peer->name()
						+ Text(u"\n此操作不能撤销。取消只能停止后续批次。", u"\nThis cannot be undone. Cancellation only stops subsequent batches."),
					.confirmed = [=, weak = base::make_weak(box)](Fn<void()> close) {
						close();
						if (weak) job->deletePreviewed();
					},
					.confirmText = Text(u"删除", u"Delete"),
				}), Ui::LayerOption::KeepOther);
			});
		}
		box->addButton(rpl::single(Text(u"关闭 / 取消任务", u"Close / cancel task")), [=] { box->closeBox(); });
		job->start();
	}), Ui::LayerOption::KeepOther);
}
} // namespace

void ShowChatTools(not_null<Window::SessionController*> controller, not_null<PeerData*> peer) {
	controller->show(Box([=](not_null<Ui::GenericBox*> box) {
		box->setTitle(rpl::single(Text(u"聊天工具", u"Chat tools")));
		box->setWidth(st::boxWideWidth);
		box->addRow(object_ptr<Ui::FlatLabel>(box, rpl::single(peer->name() + u"\n"_q + Text(
			u"范围为当前聊天的全部话题。日期按本地时区，留空表示不限；关键词匹配正文和说明文字。导出仅含文本及媒体标记，不含原文件。删除前必须预览。",
			u"Includes all topics in this chat. Dates use local time; leave blank for no limit. Keywords match text and captions. Exports contain text and media markers, not original files. Deletion requires a preview.")), st::boxLabel));
		const auto from = box->addRow(object_ptr<Ui::InputField>(box, st::defaultInputField,
			rpl::single(Text(u"开始日期 YYYY-MM-DD（可选）", u"From YYYY-MM-DD (optional)"))));
		const auto till = box->addRow(object_ptr<Ui::InputField>(box, st::defaultInputField,
			rpl::single(Text(u"结束日期 YYYY-MM-DD（可选）", u"Until YYYY-MM-DD (optional)"))));
		const auto contains = box->addRow(object_ptr<Ui::InputField>(box, st::defaultInputField,
			rpl::single(Text(u"包含文字（可选）", u"Contains text (optional)"))));
		const auto types = std::array<QString, 4>{ Text(u"文本", u"Text"), Text(u"媒体文件", u"Media files"), Text(u"投票", u"Polls"), Text(u"其他", u"Other") };
		auto checks = std::vector<not_null<Ui::Checkbox*>>();
		for (const auto &title : types) {
			checks.push_back(box->addRow(object_ptr<Ui::Checkbox>(box, rpl::single(title), true, st::defaultBoxCheckbox), QMargins(st::boxPadding.left(), 6, st::boxPadding.right(), 6)));
		}
		const auto run = [=](QString extension) {
			const auto startText = from->getLastText().trimmed();
			const auto endText = till->getLastText().trimmed();
			const auto startDate = QDate::fromString(startText, Qt::ISODate);
			const auto endDate = QDate::fromString(endText, Qt::ISODate);
			if ((!startText.isEmpty() && !startDate.isValid()) || (!endText.isEmpty() && !endDate.isValid())
				|| (startDate.isValid() && (startDate < QDate(2013, 1, 1) || startDate > QDate::currentDate()))
				|| (endDate.isValid() && (endDate < QDate(2013, 1, 1) || endDate > QDate::currentDate()))
				|| (startDate.isValid() && endDate.isValid() && startDate > endDate)) {
				controller->showToast(Text(u"请检查日期格式与先后顺序。", u"Check the date format and range."));
				return;
			}
			auto filter = ChatFilter{
				.from = startDate.isValid() ? int(QDateTime(startDate, QTime(0, 0)).toSecsSinceEpoch()) : 0,
				.till = endDate.isValid() ? int(QDateTime(endDate.addDays(1), QTime(0, 0)).toSecsSinceEpoch() - 1)
					: int(QDateTime::currentSecsSinceEpoch()),
				.types = 0,
				.contains = contains->getLastText().trimmed(),
			};
			for (auto i = 0; i != checks.size(); ++i) if (checks[i]->checked()) filter.types |= 1 << i;
			if (!filter.types) { controller->showToast(Text(u"请至少选择一种消息类型。", u"Choose at least one message type.")); return; }
			if (extension.isEmpty()) { RunJob(controller, peer, filter, {}); return; }
			QDir().mkpath(cWorkingDir() + u"exports"_q);
			FileDialog::GetWritePath(Core::App().getFileDialogParent(), Text(u"导出聊天文本", u"Export chat text"),
				extension == u"html"_q ? u"HTML (*.html)"_q : u"Text (*.txt)"_q,
				cWorkingDir() + u"exports/chat-"_q + QDateTime::currentDateTime().toString(u"yyyyMMdd-HHmmss"_q) + '.' + extension,
				[=, weak = base::make_weak(box)](QString &&path) {
					if (!weak || path.isEmpty()) return;
					if (!path.endsWith('.' + extension, Qt::CaseInsensitive)) path += '.' + extension;
					RunJob(controller, peer, filter, path);
				});
		};
		const auto add = [&](QString title, const style::icon &icon, Fn<void()> callback) {
			Settings::AddButtonWithIcon(box->verticalLayout(), rpl::single(title), st::settingsButton, { &icon })->addClickHandler(std::move(callback));
		};
		if (CanExportChatText(peer)) {
			add(Text(u"导出 HTML", u"Export HTML"), st::menuIconDownload, [=] { run(u"html"_q); });
			add(Text(u"导出 TXT", u"Export TXT"), st::menuIconDownload, [=] { run(u"txt"_q); });
		}
		add(Text(u"预览自己发送的消息…", u"Preview my messages…"), st::menuIconDelete, [=] { run({}); });
		box->addButton(tr::lng_close(), [=] { box->closeBox(); });
	}));
}
} // namespace Rovegram
