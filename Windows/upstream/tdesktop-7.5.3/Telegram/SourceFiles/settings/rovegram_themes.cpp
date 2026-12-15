#include "settings/rovegram_settings.h"

#include "core/rovegram_settings.h"
#include "core/application.h"
#include "core/core_settings.h"
#include "settings/settings_builder.h"
#include "ui/widgets/checkbox.h"
#include "ui/wrap/vertical_layout.h"
#include "window/themes/window_theme.h"
#include "window/themes/window_themes_cloud_list.h"
#include "window/window_session_controller.h"
#include "styles/style_settings.h"

namespace Rovegram {

void BuildThemes(Settings::Builder::SectionBuilder &builder) {
	using Settings::Builder::SectionBuilder;
	using Settings::Builder::WidgetContext;
	builder.addSubsectionTitle({
		.id = u"chat/rove-themes"_q,
		.title = rpl::single(Text(u"Rove 主题", u"Rove themes")),
		.keywords = { u"rove"_q, u"theme"_q, u"主题"_q, u"澄蓝"_q, u"青屿"_q },
	});
	builder.add([](const WidgetContext &ctx) {
		auto block = object_ptr<Ui::FixedHeightWidget>(ctx.container);
		const auto paths = std::array<QString, 4>{ u"clear-day"_q, u"clear-night"_q, u"cove-day"_q, u"cove-night"_q };
		const auto names = std::array<QString, 4>{ Text(u"澄蓝 · 日间", u"Clear · Day"), Text(u"澄蓝 · 夜间", u"Clear · Night"), Text(u"青屿 · 日间", u"Cove · Day"), Text(u"青屿 · 夜间", u"Cove · Night") };
		const auto pathFor = [=](int index) { return u":/gui/art/rovegram/themes/"_q + paths[index] + u".tdesktop-theme"_q; };
		const auto chosen = [=] {
			const auto path = Window::Theme::Background()->themeObject().pathAbsolute;
			for (auto i = 0; i != 4; ++i) if (path == pathFor(i)) return i;
			return -1;
		};
		const auto group = std::make_shared<Ui::RadiobuttonGroup>(chosen());
		auto buttons = std::vector<Ui::Radiobutton*>();
		const auto walls = std::array{ 0xE8EBF2, 0x191F2B, 0xE5EBE7, 0x1A1C1F };
		const auto outgoing = std::array{ 0xDCE5F4, 0x334764, 0xD4E4DF, 0x363A3F };
		const auto incoming = std::array{ 0xFAFAFC, 0x2B303B, 0xFAFAF7, 0x292C30 };
		const auto secondary = std::array{ 0x596376, 0xAFB8C8, 0x53675F, 0xBEC3C9 };
		const auto accent = std::array{ 0x405F91, 0xA6BEE7, 0x2C6474, 0xA3CDBB };
		for (auto i = 0; i != 4; ++i) {
			const auto dark = bool(i % 2);
			auto background = QImage(80, 92, QImage::Format_RGB32);
			background.fill(QColor::fromRgb(walls[i]));
			auto check = std::make_unique<Window::Theme::CloudListCheck>(Window::Theme::CloudListColors{
				.background = background,
				.sent = QColor::fromRgb(outgoing[i]),
				.received = QColor::fromRgb(incoming[i]),
				.radiobuttonInactive = QColor::fromRgb(secondary[i]),
				.radiobuttonActive = QColor::fromRgb(accent[i]),
			}, chosen() == i);
			const auto weakCheck = check.get();
			const auto button = Ui::CreateChild<Ui::Radiobutton>(block.data(), group, i,
				names[i], st::settingsTheme, std::move(check));
			weakCheck->setUpdateCallback([=] { button->update(); });
			button->setCheckAlignment(style::al_top);
			button->addClickHandler([=] {
				if (chosen() == i) return;
				const auto apply = [=] {
					if (Window::Theme::IsNightMode() != dark) {
						Window::Theme::ToggleNightMode(pathFor(i));
					} else if (!Window::Theme::Apply(pathFor(i))) {
						ctx.controller->showToast(Text(u"无法应用主题", u"Could not apply theme"));
						return;
					}
					Window::Theme::KeepApplied();
				};
				// An explicit preset selection applies immediately, without a save box.
				// Disable system following only if it conflicts with this selection.
				if (Window::Theme::IsNightMode() != dark
						&& !Window::Theme::Background()->nightModeChangeAllowed()) {
					Core::App().settings().setSystemDarkModeEnabled(false);
					Core::App().saveSettingsDelayed();
				}
				apply();
			});
			buttons.push_back(button);
		}
		block->widthValue() | rpl::on_next([=, raw = block.data()](int width) {
			const auto margin = st::settingsButtonNoIcon.padding.left();
			const auto available = std::max(1, width - 2 * margin);
			const auto desired = st::settingsThemePreviewSize.width();
			const auto minimumSkip = st::settingsThemeMinSkip;
			const auto columns = (available >= 4 * desired - minimumSkip)
				? 4 : (available >= 2 * desired - minimumSkip) ? 2 : 1;
			// CloudListCheck crops its native-size preview; never stretch past it.
			const auto cell = std::max(1, std::min(desired,
				(available - (columns - 1) * minimumSkip) / columns));
			const auto skip = (columns > 1)
				? (available - columns * cell) / double(columns - 1) : 0.;
			auto height = 0;
			for (auto i = 0; i != 4; ++i) {
				buttons[i]->resizeToWidth(cell);
				height = std::max(height, buttons[i]->height());
			}
			for (auto i = 0; i != 4; ++i) {
				buttons[i]->moveToLeft(margin + int((i % columns) * (cell + skip)),
					(i / columns) * height);
			}
			raw->resize(width, ((4 + columns - 1) / columns) * height);
		}, block->lifetime());
		Window::Theme::Background()->updates() | rpl::on_next([=](const auto &) {
			group->setValue(chosen());
		}, block->lifetime());
		return SectionBuilder::WidgetToAdd{ .widget = std::move(block) };
	});
	builder.addSkip();
}

} // namespace Rovegram
