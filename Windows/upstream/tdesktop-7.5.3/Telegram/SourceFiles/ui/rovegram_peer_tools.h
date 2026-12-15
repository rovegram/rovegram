#pragma once
class PeerData;
namespace Window { class SessionController; }
namespace Rovegram {
void ShowPeerIdentity(not_null<Window::SessionController*> controller, not_null<PeerData*> peer);
void JumpToFirst(not_null<Window::SessionController*> controller, not_null<PeerData*> peer);
}
