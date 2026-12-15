#pragma once
#include "settings/settings_type.h"

namespace Settings::Builder { class SectionBuilder; }
namespace Window { class SessionController; }
namespace Rovegram {
[[nodiscard]] Settings::Type SettingsId();
void BuildSettings(Settings::Builder::SectionBuilder &builder);
void BuildThemes(Settings::Builder::SectionBuilder &builder);
void BuildUpdateSettings(Settings::Builder::SectionBuilder &builder, bool atTop);
void ShowForwardTasks(not_null<Window::SessionController*> controller);
}
