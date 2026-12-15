#include "data/rovegram_local_pins.h"

#include "dialogs/dialogs_entry.h"
#include "history/history.h"
#include "data/data_peer.h"
#include "data/data_session.h"
#include "main/main_session.h"
#include <QtCore/QSettings>
#include <QtCore/QMap>

namespace Rovegram {
namespace {
QMap<QString, uint32> Cache;
bool Loaded = false;
void Load() {
	if (Loaded) return;
	QSettings settings(cWorkingDir() + u"settings/local-pins.ini"_q, QSettings::IniFormat);
	for (const auto &key : settings.allKeys()) {
		const auto value = settings.value(key).toUInt();
		if (value && value < 0x40000000U) Cache.insert(key, value);
	}
	Loaded = true;
}
QString Key(const Dialogs::Entry *entry, int filterId) {
	const auto history = entry->asHistory();
	return history ? QString(u"%1/%2/%3"_q)
		.arg(entry->session().uniqueId()).arg(filterId).arg(history->peer->id.value)
		: QString();
}
} // namespace

uint32 LocalPinRank(const Dialogs::Entry *entry, int filterId) {
	Load();
	return Cache.value(Key(entry, filterId));
}

bool ToggleLocalPin(Dialogs::Entry *entry, int filterId) {
	Load();
	const auto key = Key(entry, filterId);
	if (key.isEmpty()) return false;
	auto rank = uint32(0);
	if (!Cache.contains(key)) {
		for (const auto value : Cache) rank = std::max(rank, value);
		if (rank >= 0x3FFFFFFEU) return false;
		++rank;
	}
	QSettings settings(cWorkingDir() + u"settings/local-pins.ini"_q, QSettings::IniFormat);
	if (rank) settings.setValue(key, rank); else settings.remove(key);
	settings.sync();
	if (settings.status() != QSettings::NoError) return false;
	if (rank) Cache.insert(key, rank); else Cache.remove(key);
	entry->updateChatListSortPosition();
	entry->updateChatListEntry();
	entry->owner().notifyPinnedDialogsOrderUpdated();
	return true;
}
} // namespace Rovegram
