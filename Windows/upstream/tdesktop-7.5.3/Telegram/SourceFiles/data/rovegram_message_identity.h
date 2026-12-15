#pragma once

namespace Rovegram {
struct MessageIdentity {
	bool hasSender = false;
	bool senderIsSelf = false;
	bool channel = false;
	bool outgoing = false;
	bool savedMessages = false;
};
[[nodiscard]] constexpr bool IsOwnMessage(MessageIdentity identity) {
	// An explicit different author always wins, including anonymous channel posts.
	if (identity.hasSender) return identity.senderIsSelf;
	// Saved Messages can omit both from_id and out. Other non-channel outgoing
	// messages may omit from_id. Channel authorship must never be inferred.
	return !identity.channel && (identity.outgoing || identity.savedMessages);
}
} // namespace Rovegram
