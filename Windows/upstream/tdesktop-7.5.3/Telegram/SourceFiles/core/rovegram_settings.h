#pragma once

#include <rpl/producer.h>

namespace Main { class Session; }

namespace Rovegram {

enum class Option { Accounts, Selection, Downloads, ForwardRetries, ForwardInterval, Translation, AutoModels, Theme, Icon };
[[nodiscard]] int Get(Option option);
[[nodiscard]] bool Set(Option option, int value);
[[nodiscard]] std::vector<int> Choices(Option option);
[[nodiscard]] rpl::producer<> Changes();
[[nodiscard]] int TranslationMode(not_null<Main::Session*> session);
void InitializeTranslationMode(not_null<Main::Session*> session, bool restored);
[[nodiscard]] bool SetTranslationMode(not_null<Main::Session*> session, int mode);
[[nodiscard]] rpl::producer<bool> LocalTranslationEnabled(not_null<Main::Session*> session);
void RememberAccountSlot(const QString &domain, int index);
[[nodiscard]] std::vector<int> AccountStorageSlots(const QString &domain);
[[nodiscard]] int AccountLimit();
[[nodiscard]] int SelectionLimit();
[[nodiscard]] QString Text(const char16_t *chinese, const char16_t *english);

} // namespace Rovegram
