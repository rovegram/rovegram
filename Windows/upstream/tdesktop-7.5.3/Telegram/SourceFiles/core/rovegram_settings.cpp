#include "core/rovegram_settings.h"

#include "lang/lang_instance.h"
#include "main/main_session.h"
#include <QtCore/QSettings>
#include <QtCore/QFile>
#include <QtCore/QJsonDocument>
#include <QtCore/QJsonObject>
#include <QtCore/QJsonArray>
#include <rpl/event_stream.h>
#include <limits>
#include <map>
#include <Windows.h>

namespace Rovegram {
namespace {
rpl::event_stream<> Changed;
std::map<Option, int> Cached;
QString Key(Option option) {
	switch (option) {
	case Option::Accounts: return u"accounts"_q;
	case Option::Selection: return u"selection"_q;
	case Option::Downloads: return u"downloads"_q;
	case Option::ForwardRetries: return u"forward-retries"_q;
	case Option::ForwardInterval: return u"forward-interval"_q;
	case Option::Translation: return u"translation"_q;
	case Option::AutoModels: return u"auto-models"_q;
	case Option::Theme: return u"theme"_q;
	case Option::Icon: return u"icon"_q;
	}
	Unexpected("Rovegram option");
}
} // namespace

std::vector<int> Choices(Option option) {
	switch (option) {
	case Option::Accounts: return { 6, 10, 20, 0 };
	case Option::Selection: return { 100, 200, 300 };
	case Option::Downloads: return { 1, 3, 5, 7, 9 };
	case Option::ForwardRetries: return { 1, 3, 5, 7 };
	case Option::ForwardInterval: return { 400, 800, 1500, 3000, 5000 };
	case Option::Translation: return { 0, 1, 2 };
	case Option::AutoModels: return { 4, 6, 8, 0 };
	case Option::Theme: return { 0, 1, 2, 3 };
	case Option::Icon: return { 0, 1, 2, 3 };
	}
	Unexpected("Rovegram option");
}

int Get(Option option) {
	if (const auto found = Cached.find(option); found != Cached.end()) return found->second;
	QSettings settings(cWorkingDir() + u"settings/rovegram.ini"_q, QSettings::IniFormat);
	const auto choices = Choices(option);
	auto memory = MEMORYSTATUSEX{ sizeof(MEMORYSTATUSEX) };
	const auto lowMemory = GlobalMemoryStatusEx(&memory) && memory.ullTotalPhys < 8ULL * 1024 * 1024 * 1024;
	const auto fallback = option == Option::Downloads ? (lowMemory ? 1 : 3)
		: option == Option::ForwardRetries ? 3 : choices.front();
	const auto value = settings.value(Key(option), fallback).toInt();
	return Cached[option] = ranges::contains(choices, value) ? value : fallback;
}

bool Set(Option option, int value) {
	if (!ranges::contains(Choices(option), value)) return false;
	QSettings settings(cWorkingDir() + u"settings/rovegram.ini"_q, QSettings::IniFormat);
	settings.setValue(Key(option), value);
	settings.sync();
	if (settings.status() != QSettings::NoError) return false;
	Cached[option] = value;
	Changed.fire({});
	return true;
}

rpl::producer<> Changes() { return Changed.events(); }
int TranslationMode(not_null<Main::Session*> session) {
	QSettings settings(cWorkingDir() + u"settings/rovegram.ini"_q, QSettings::IniFormat);
	const auto key = u"translation-accounts/"_q + QString::number(session->uniqueId());
	const auto value = settings.value(key, 0).toInt();
	return (value >= 0 && value <= 2) ? value : 0;
}

void InitializeTranslationMode(not_null<Main::Session*> session, bool restored) {
	QSettings settings(cWorkingDir() + u"settings/rovegram.ini"_q, QSettings::IniFormat);
	const auto key = u"translation-accounts/"_q + QString::number(session->uniqueId());
	if (!settings.contains(key)) {
		const auto legacy = restored ? settings.value(u"translation"_q, 0).toInt() : 0;
		settings.setValue(key, (legacy >= 0 && legacy <= 2) ? legacy : 0);
		settings.sync();
	}
}

bool SetTranslationMode(not_null<Main::Session*> session, int mode) {
	if (mode < 0 || mode > 2) return false;
	QSettings settings(cWorkingDir() + u"settings/rovegram.ini"_q, QSettings::IniFormat);
	settings.setValue(u"translation-accounts/"_q + QString::number(session->uniqueId()), mode);
	settings.sync();
	if (settings.status() != QSettings::NoError) return false;
	Changed.fire({});
	return true;
}

rpl::producer<bool> LocalTranslationEnabled(not_null<Main::Session*> session) {
	return rpl::single(rpl::empty) | rpl::then(Changes())
		| rpl::map([=] { return TranslationMode(session) != 2; });
}
std::vector<int> AccountStorageSlots(const QString &domain) {
	QSettings settings(cWorkingDir() + u"settings/rovegram.ini"_q, QSettings::IniFormat);
	auto result = std::vector<int>{ 0, 1, 2, 3, 4, 5 };
	for (const auto &text : settings.value(u"account-slots/"_q + QString::fromLatin1(domain.toUtf8().toHex())).toStringList()) {
		auto ok = false;
		const auto value = text.toInt(&ok);
		if (ok && value >= 0 && value < std::numeric_limits<int>::max() && !ranges::contains(result, value)) result.push_back(value);
	}
	return result;
}
void RememberAccountSlot(const QString &domain, int index) {
	if (index < 6) return;
	auto indexes = AccountStorageSlots(domain);
	if (ranges::contains(indexes, index)) return;
	indexes.push_back(index);
	auto values = QStringList();
	for (const auto slot : indexes) values.push_back(QString::number(slot));
	QSettings settings(cWorkingDir() + u"settings/rovegram.ini"_q, QSettings::IniFormat);
	settings.setValue(u"account-slots/"_q + QString::fromLatin1(domain.toUtf8().toHex()), values);
	settings.sync();
}
int AccountLimit() {
	const auto limit = Get(Option::Accounts);
	return limit ? limit : std::numeric_limits<int>::max();
}
int SelectionLimit() { return Get(Option::Selection); }
QString Text(const char16_t *chinese, const char16_t *english) {
	static const auto catalog = [] {
		QFile file(u":/gui/langs/rovegram.json"_q);
		return file.open(QIODevice::ReadOnly) ? QJsonDocument::fromJson(file.readAll()).object() : QJsonObject();
	}();
	const auto id = Lang::GetInstance().id().toLower().replace('_', '-');
	const auto traditional = id.startsWith(u"zh-hant"_q) || id.startsWith(u"zh-tw"_q) || id.startsWith(u"zh-hk"_q);
	const auto language = traditional ? u"zh-hant"_q : id.section('-', 0, 0);
	const auto key = QString::fromUtf16(english);
	const auto languages = catalog.value(u"languages"_q).toArray();
	for (auto i = 0; i != languages.size(); ++i) {
		if (languages[i].toString() != language) continue;
		const auto values = catalog.value(u"strings"_q).toObject().value(key).toArray();
		const auto text = i < values.size() ? values[i].toString() : QString();
		if (!text.isEmpty()) return text;
		break;
	}
	return id.startsWith(u"zh"_q) ? QString::fromUtf16(chinese) : key;
}
} // namespace Rovegram
