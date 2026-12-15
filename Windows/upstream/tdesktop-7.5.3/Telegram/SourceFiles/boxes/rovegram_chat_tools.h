#pragma once
class PeerData;
namespace Window { class SessionController; }
namespace Rovegram {
void ShowChatTools(not_null<Window::SessionController*> controller, not_null<PeerData*> peer);
}
