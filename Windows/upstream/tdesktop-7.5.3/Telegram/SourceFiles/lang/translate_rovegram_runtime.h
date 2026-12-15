#pragma once

#include <QtCore/QString>
#include <functional>

class QObject;

namespace Rovegram {
[[nodiscard]] QString TranslationAssets();
[[nodiscard]] bool TranslationRuntimeReady();
void EnsureTranslationRuntime(QObject *context, std::function<void(bool)> done,
	std::function<void(qint64, qint64)> progress = {});
void CancelTranslationRuntime(QObject *context);
} // namespace Rovegram
