#pragma once

#include "lang/translate_provider.h"

class QProcess;

namespace Rovegram {
// A feed must neither download a model nor silently fall back to an RPC.
[[nodiscard]] std::unique_ptr<Ui::TranslateProvider> CreateNewsTranslator(
	not_null<Main::Session*> session);
[[nodiscard]] std::unique_ptr<Ui::TranslateProvider> CreateTranslateProvider(
	not_null<Main::Session*> session, bool fullChat = false);
[[nodiscard]] QString TranslationRuntime();
[[nodiscard]] QString TranslationData();
void ConfigureTranslationProcess(QProcess &process, const QStringList &arguments = {});
} // namespace Rovegram
