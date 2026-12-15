#include "ui/rovegram_peer_tools.h"

#include "core/rovegram_settings.h"
#include "data/rovegram_registration_estimate.h"
#include "data/data_peer.h"
#include "data/data_session.h"
#include "data/data_user.h"
#include "main/main_session.h"
#include "apiwrap.h"
#include "history/history.h"
#include "dialogs/dialogs_key.h"
#include "ui/image/image_location.h"
#include "ui/layers/generic_box.h"
#include "ui/widgets/labels.h"
#include "window/window_session_controller.h"
#include "lang/lang_keys.h"
#include "styles/style_layers.h"
#include <QtGui/QClipboard>
#include <QtGui/QGuiApplication>
#include <QtCore/QDateTime>

namespace Rovegram {
void ShowPeerIdentity(not_null<Window::SessionController*> controller, not_null<PeerData*> peer) {
	const auto id = peer->isUser() ? peerToUser(peer->id).bare
		: peer->isChat() ? peerToChat(peer->id).bare : peerToChannel(peer->id).bare;
	const auto location = peer->userpicLocation();
	const auto storage = std::get_if<StorageFileLocation>(&location.file().data);
	const auto dc = storage ? storage->dcId() : 0;
	auto lines = Text(u"Telegram ID：", u"Telegram ID: ") + QString::number(id)
		+ '\n' + Text(u"头像存储 DC：", u"Avatar storage DC: ")
		+ (dc ? QString::number(dc) : Text(u"不可用", u"Unavailable"));
	if (peer->isUser()) {
		const auto supplied = QDate(peer->registrationYear(), peer->registrationMonth(), 1);
		if (supplied.isValid()) {
			lines += u"\n\n"_q + Text(u"注册月份（Telegram 提供）：", u"Registration month (supplied by Telegram): ")
				+ supplied.toString(u"yyyy-MM"_q);
		} else {
			const auto seconds = EstimateRegistration(id);
			lines += u"\n\n"_q + Text(u"注册时间（仅按 ID 估算）：", u"Registration month (ID estimate only): ")
				+ (seconds ? QDateTime::fromSecsSinceEpoch(seconds, QTimeZone::UTC).toString(u"yyyy-MM"_q)
					: Text(u"超出样本范围，无法估算", u"Outside sample range"));
			lines += u"\n"_q + Text(u"不是 Telegram 提供的注册日期，不能作为账号年龄证明。",
				u"Not a registration date supplied by Telegram or proof of account age.");
		}
	}
	controller->show(Box([=](not_null<Ui::GenericBox*> box) {
		box->setTitle(rpl::single(Text(u"资料工具", u"Profile tools")));
		box->addRow(object_ptr<Ui::FlatLabel>(box, rpl::single(lines), st::boxLabel));
		box->addButton(rpl::single(Text(u"复制 ID", u"Copy ID")), [=] {
			QGuiApplication::clipboard()->setText(QString::number(id));
			controller->showToast(Text(u"ID 已复制", u"ID copied"));
		});
		if (dc) box->addButton(rpl::single(Text(u"复制 DC", u"Copy DC")), [=] {
			QGuiApplication::clipboard()->setText(QString::number(dc));
		});
		box->addButton(tr::lng_close(), [=] { box->closeBox(); });
	}));
}

void JumpToFirst(not_null<Window::SessionController*> controller, not_null<PeerData*> peer) {
	const auto weak = base::make_weak(controller);
	peer->session().api().resolveJumpToDate(peer->owner().history(peer), QDate(2013, 1, 1),
		[=](not_null<PeerData*> resolved, MsgId id) {
			if (const auto strong = weak.get()) {
				strong->showPeerHistory(resolved, Window::SectionShow::Way::Forward, id);
			}
		});
}
} // namespace Rovegram
