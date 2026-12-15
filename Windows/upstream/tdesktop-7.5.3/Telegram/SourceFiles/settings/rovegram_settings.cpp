#include "settings/rovegram_settings.h"

#include "apiwrap.h"
#include "api/api_rovegram_forward_queue.h"
#include "boxes/language_box.h"
#include "core/file_utilities.h"
#include "core/rovegram_settings.h"
#include "core/rovegram_version.h"
#include "core/version.h"
#include "lang/lang_keys.h"
#include "lang/translate_rovegram_models.h"
#include "main/main_session.h"
#include "settings/rovegram_translation.h"
#include "settings/settings_builder.h"
#include "settings/settings_common_session.h"
#include "settings/sections/settings_main.h"
#include "ui/layers/generic_box.h"
#include "ui/widgets/buttons.h"
#include "ui/widgets/checkbox.h"
#include "ui/widgets/labels.h"
#include "ui/widgets/popup_menu.h"
#include "ui/widgets/menu/menu_action.h"
#include "ui/wrap/vertical_layout.h"
#include "ui/vertical_list.h"
#include "window/window_session_controller.h"
#include "styles/style_settings.h"
#include "styles/style_layers.h"
#include "styles/style_menu_icons.h"
#include "styles/style_media_player.h"
#include <QtGui/QClipboard>
#include <QtGui/QGuiApplication>

namespace Rovegram {
namespace {

using Settings::Builder::SectionBuilder;

QString Label(Option option, int value) {
	if (option == Option::Translation) {
		return value == 0 ? Text(u"自动", u"Automatic")
			: value == 1 ? Text(u"仅本机", u"Local only")
			: Text(u"仅 Telegram", u"Telegram only");
	}
	if ((option == Option::Accounts || option == Option::AutoModels) && !value) return Text(u"无限", u"Unlimited");
	if (option == Option::ForwardInterval) {
		return QString::number(value / 1000., 'g', 3) + Text(u" 秒", u" seconds");
	}
	return QString::number(value);
}

void FillOptionMenu(not_null<Ui::PopupMenu*> menu,
		not_null<Window::SessionController*> controller,
		not_null<Main::Session*> session, Option option) {
	const auto current = (option == Option::Translation)
		? TranslationMode(session) : Get(option);
	for (const auto choice : Choices(option)) {
		const auto selected = (choice == current);
		const auto icon = selected ? &st::mediaPlayerMenuCheck : nullptr;
		const auto action = menu->addAction(Label(option, choice), [=] {
			const auto saved = choice == current || (option == Option::Translation
				? SetTranslationMode(session, choice) : Set(option, choice));
			if (!saved) controller->showToast(Text(u"无法保存设置", u"Could not save setting"));
		}, icon, icon);
		action->setCheckable(true);
		action->setChecked(selected);
	}
}

void AttachMenu(not_null<Ui::SettingsButton*> button,
		Fn<void(not_null<Ui::PopupMenu*>)> fill) {
	const auto menu = button->lifetime().make_state<base::unique_qptr<Ui::PopupMenu>>();
	button->addClickHandler([=] {
		if (*menu && (*menu)->isVisible()) {
			(*menu)->hideMenu();
			return;
		}
		*menu = base::make_unique_q<Ui::PopupMenu>(button, st::popupMenuWithIcons);
		fill(menu->get());
		const auto rtl = style::RightToLeft();
		(*menu)->setForcedOrigin(rtl
			? Ui::PanelAnimation::Origin::TopLeft
			: Ui::PanelAnimation::Origin::TopRight);
		(*menu)->popup(button->mapToGlobal(QPoint(
			rtl ? st::settingsButton.padding.left()
				: button->width() - st::settingsButton.padding.right(),
			button->height())));
	});
}

void BuildContent(SectionBuilder &builder) {
	const auto controller = builder.controller();
	const auto session = builder.session();
	const auto choose = [&](Option option, QString id, QString title,
			const style::icon &icon, QStringList words) {
		const auto value = [=] { return option == Option::Translation ? TranslationMode(session) : Get(option); };
		const auto parent = builder.addButton({
			.id = id,
			.title = rpl::single(title),
			.icon = { &icon },
			.label = rpl::single(rpl::empty) | rpl::then(Changes())
				| rpl::map([=] { return Label(option, value()); }),
			.keywords = std::move(words),
		});
		if (parent) {
			parent->setAllowTextLines(2);
			AttachMenu(parent, [=](not_null<Ui::PopupMenu*> menu) {
				FillOptionMenu(menu, controller, session, option);
			});
		}
	};
	builder.addSkip();
	builder.addSubsectionTitle(rpl::single(Text(u"翻译 · 当前账号", u"Translation · this account")));
	choose(Option::Translation, u"rovegram/translation"_q,
		Text(u"翻译方式", u"Translation mode"), st::menuIconTranslate,
		{ u"translation"_q, u"翻译"_q, u"automatic"_q });
	choose(Option::AutoModels, u"rovegram/auto-models"_q,
		Text(u"自动下载模型上限", u"Automatic model download limit"), st::menuIconDownload,
		{ u"models"_q, u"自动下载"_q });
	builder.addButton({
		.id = u"rovegram/models"_q,
		.title = rpl::single(Text(u"本机翻译模型", u"Local translation models")),
		.icon = { &st::menuIconDownload },
		.label = ModelManager::Instance().changes() | rpl::map([] {
			return ModelManager::Instance().summary();
		}),
		.onClick = [show = builder.showOther()] { show(ModelsId()); },
		.keywords = { u"models"_q, u"download"_q, u"模型"_q, u"离线"_q },
	});
	builder.addButton({
		.id = u"rovegram/translation-display"_q,
		.title = rpl::single(Text(u"翻译设置", u"Translation settings")),
		.icon = { &st::menuIconSettings },
		.onClick = [=] { controller->show(Box<LanguageBox>(controller)); },
		.keywords = { u"languages"_q, u"忽略语言"_q },
	});
	builder.addSkip();
	builder.addDivider();
	builder.addSkip();
	builder.addSubsectionTitle(rpl::single(Text(u"账号", u"Accounts")));
	choose(Option::Accounts, u"rovegram/accounts"_q, Text(u"可添加账号数", u"Account capacity"),
		st::menuIconProfile, { u"accounts"_q, u"账号"_q });
	builder.addSkip();
	builder.addDivider();
	builder.addSkip();
	builder.addSubsectionTitle(rpl::single(Text(u"消息与文件", u"Messages and files")));
	choose(Option::Selection, u"rovegram/selection"_q, Text(u"消息多选上限", u"Message selection limit"),
		st::menuIconDiscussion, { u"selection"_q, u"多选"_q });
	choose(Option::Downloads, u"rovegram/downloads"_q, Text(u"批量保存同时下载数", u"Concurrent media downloads"),
		st::menuIconDownload, { u"downloads"_q, u"保存"_q });
	const auto forwarding = builder.addButton({
		.id = u"rovegram/forward-options"_q,
		.title = rpl::single(Text(u"转发高级选项", u"Advanced forwarding options")),
		.icon = { &st::menuIconManage },
		.keywords = { u"forward"_q, u"转发"_q, u"interval"_q, u"间隔"_q, u"retries"_q, u"重试"_q },
	});
	if (forwarding) AttachMenu(forwarding, [=](not_null<Ui::PopupMenu*> menu) {
		for (const auto option : { Option::ForwardInterval, Option::ForwardRetries }) {
			auto submenu = std::make_unique<Ui::PopupMenu>(menu, st::popupMenuWithIcons);
			FillOptionMenu(submenu.get(), controller, session, option);
			menu->addAction((option == Option::ForwardInterval
				? Text(u"批次间隔", u"Delay between batches") : Text(u"失败重试", u"Retry attempts"))
				+ u" · "_q + Label(option, Get(option)), std::move(submenu),
				option == Option::ForwardInterval ? &st::menuIconSchedule : &st::menuIconRestore);
		}
	});
	builder.addSkip();
	builder.addDivider();
	builder.addSkip();
	builder.addSubsectionTitle(rpl::single(Text(u"关于 Rovegram", u"About Rovegram")));
	builder.addButton({
		.id = u"rovegram/version"_q,
		.title = rpl::single(u"Rovegram "_q + QString::fromLatin1(ProductVersion)),
		.st = &st::settingsButtonNoIcon,
		.label = rpl::single(Text(u"Windows x64 · 便携版", u"Windows x64 · Portable")),
		.onClick = [=] {
			const auto details = u"Rovegram %1\nBuild %2 · %3\nWindows x64 · Portable\nTelegram Desktop %4"_q
				.arg(QString::fromLatin1(ProductVersion))
				.arg(BuildNumber)
				.arg(QString::fromLatin1(UpdateChannel))
				.arg(QString::fromLatin1(AppVersionStr));
			controller->show(Box([=](not_null<Ui::GenericBox*> box) {
				box->setTitle(rpl::single(Text(u"关于 Rovegram", u"About Rovegram")));
				box->addRow(object_ptr<Ui::FlatLabel>(box, details, st::boxLabel));
				box->addButton(rpl::single(Text(u"复制版本信息", u"Copy version info")), [=] {
					QGuiApplication::clipboard()->setText(details);
					controller->showToast(Text(u"版本信息已复制", u"Version info copied"));
				});
				box->addButton(tr::lng_close(), [=] { box->closeBox(); });
			}));
		},
		.keywords = { u"version"_q, u"版本"_q },
	});
	builder.addSkip();
}

class RoveSection final : public Settings::Section<RoveSection> {
public:
	RoveSection(QWidget *parent, not_null<Window::SessionController*> controller);
	rpl::producer<QString> title() override {
		return rpl::single(Text(u"Rove 设置", u"Rove Settings"));
	}

};

const auto Meta = Settings::Builder::BuildHelper({
	.id = RoveSection::Id(),
	.parentId = Settings::MainId(),
	.title = &tr::lng_rove_settings,
	.icon = &st::menuIconManage,
}, [](SectionBuilder &builder) { BuildContent(builder); });

RoveSection::RoveSection(QWidget *parent, not_null<Window::SessionController*> controller)
: Section(parent, controller) {
	const auto content = Ui::CreateChild<Ui::VerticalLayout>(this);
	build(content, Meta.build);
	Ui::ResizeFitChild(this, content);
}

} // namespace

Settings::Type SettingsId() { return RoveSection::Id(); }

void BuildSettings(SectionBuilder &builder) {
	builder.addSectionButton({
		.title = rpl::single(Text(u"Rove 设置", u"Rove Settings")),
		.targetSection = SettingsId(),
		.icon = { &st::menuIconManage },
		.keywords = { u"rovegram"_q, u"账号"_q, u"翻译"_q, u"保存"_q },
	});
}

void BuildUpdateSettings(SectionBuilder &builder, bool atTop) {
	if (!atTop) builder.addDivider();
	builder.addSkip();
	builder.addSubsectionTitle({ .id = u"advanced/version"_q,
		.title = rpl::single(u"Rovegram "_q + QString::fromLatin1(ProductVersion)),
		.keywords = { u"version"_q, u"版本"_q } });
	if (atTop) builder.addDivider();
}

void ShowForwardTasks(not_null<Window::SessionController*> controller) {
	controller->show(Box([=](not_null<Ui::GenericBox*> box) {
		const auto queue = QPointer<ForwardQueue>(&controller->session().api().roveForwardQueue());
		box->setTitle(rpl::single(Text(u"转发进度", u"Forwarding progress")));
		box->addRow(object_ptr<Ui::FlatLabel>(box, queue->status(), st::boxLabel));
		box->addButton(rpl::single(Text(u"停止后续转发", u"Stop further forwarding")), [=] {
			if (queue) queue->cancel();
			controller->showToast(Text(u"已停止后续转发", u"Further forwarding stopped"));
		});
		box->addButton(tr::lng_close(), [=] { box->closeBox(); });
	}));
}

} // namespace Rovegram
