#include "boxes/rovegram_save_box.h"
#include "core/application.h"
#include "chat_helpers/compose/compose_show.h"
#include "core/file_utilities.h"
#include "core/rovegram_settings.h"
#include "storage/rovegram_save_tasks.h"
#include "ui/layers/generic_box.h"
#include "ui/widgets/labels.h"
#include "window/window_session_controller.h"
#include "lang/lang_keys.h"
#include "styles/style_layers.h"
#include <QtCore/QDir>

namespace Rovegram {
void ShowSaveSelected(not_null<Window::SessionNavigation*> controller, MessageIdsList ids) {
	if (ids.empty()) return;
	QDir().mkpath(cWorkingDir() + u"downloads"_q);
	FileDialog::GetFolder(Core::App().getFileDialogParent(), Text(u"批量保存到文件夹", u"Save selected media to folder"),
		cWorkingDir() + u"downloads"_q, [=, weak = base::make_weak(controller)](QString &&directory) {
			if (!weak || directory.isEmpty()) return;
			controller->uiShow()->showBox(Box([=](not_null<Ui::GenericBox*> box) {
				box->setTitle(rpl::single(Text(u"批量保存", u"Save selected media")));
				box->addRow(object_ptr<Ui::FlatLabel>(box, rpl::single(Text(
					u"关闭此窗口将停止后续下载。受保护内容、非媒体消息及被其他任务占用的文件会跳过。保存不会覆盖同名文件。",
					u"Closing this window stops pending downloads. Protected content, non-media messages and files used by other downloads are skipped. Existing files are never overwritten.")), st::boxLabel));
				const auto tasks = box->lifetime().make_state<SaveTasks>(&controller->session(), ids, directory, Get(Option::Downloads));
				box->addRow(object_ptr<Ui::FlatLabel>(box, tasks->status(), st::boxLabel));
				box->addButton(rpl::single(Text(u"停止", u"Stop")), [=] { tasks->cancel(); });
				box->addButton(tr::lng_close(), [=] { box->closeBox(); });
				tasks->start();
			}));
		});
}
} // namespace Rovegram
