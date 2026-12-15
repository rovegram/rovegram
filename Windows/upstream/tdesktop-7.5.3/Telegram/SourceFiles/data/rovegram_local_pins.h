#pragma once

namespace Dialogs { class Entry; }
namespace Rovegram {
[[nodiscard]] uint32 LocalPinRank(const Dialogs::Entry *entry, int filterId);
[[nodiscard]] bool ToggleLocalPin(Dialogs::Entry *entry, int filterId);
}
