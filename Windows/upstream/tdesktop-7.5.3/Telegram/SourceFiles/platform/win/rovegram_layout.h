#pragma once

#include <QtCore/QString>

namespace Rovegram::Portable {

inline const auto BuildReport = QStringLiteral("modules/rovegram/rovegram-build.json");
[[nodiscard]] QString UpdateDirectory(const QString &root);
[[nodiscard]] bool LegacyUpdatePending(const QString &root);
[[nodiscard]] bool LegacyUpdaterRunning(const QString &root);
[[nodiscard]] QString PrepareLayout(const QString &root, QString *error);
[[nodiscard]] QString RebaseUserPath(const QString &root, const QString &path);

} // namespace Rovegram::Portable
