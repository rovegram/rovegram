#pragma once
#include "data/data_msg_id.h"
namespace Window { class SessionNavigation; }
namespace Rovegram {
void ShowSaveSelected(not_null<Window::SessionNavigation*> controller, MessageIdsList ids);
}
