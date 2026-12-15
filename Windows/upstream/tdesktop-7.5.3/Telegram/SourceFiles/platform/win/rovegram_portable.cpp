#include "platform/win/rovegram_portable.h"
#include "platform/win/rovegram_layout.h"

#include <QtCore/QDir>
#include <QtCore/QFileInfo>
#include <QtCore/QSettings>
#include <QtCore/QTemporaryFile>
#include <QtCore/QCoreApplication>

#include <windows.h>
#include <cstdio>
#include <cstdlib>

namespace Platform {
namespace {

bool IsRedirected(const QString &path) {
	const auto native = QDir::toNativeSeparators(path).toStdWString();
	const auto attributes = GetFileAttributesW(native.c_str());
	return (attributes != INVALID_FILE_ATTRIBUTES)
		&& (attributes & FILE_ATTRIBUTE_REPARSE_POINT);
}

bool PortableError(const QString &path) {
	const auto message = u"Rovegram cannot use its portable data folder:\n%1\n\n"
		"Move the complete Rovegram folder to a writable location. "
		"Data will not be stored in another location."_q.arg(path);
	MessageBoxW(nullptr, message.toStdWString().c_str(),
		L"Rovegram", MB_OK | MB_ICONERROR);
	return false;
}

} // namespace

bool PrepareRovegramPortable() {
	if (cExeDir().isEmpty()) {
		return PortableError(QString());
	}
	const auto executable = QDir(cExeDir()).canonicalPath();
	if (executable.isEmpty()) {
		return PortableError(cExeDir());
	}
	auto layoutError = QString();
	const auto root = Rovegram::Portable::PrepareLayout(executable, &layoutError);
	if (root.isEmpty()) return PortableError(layoutError);
	for (const auto &relative : {
		QString(),
		u"tdata"_q,
		u"temp"_q,
		u"cache"_q,
		u"settings"_q,
		u"downloads"_q,
		u"profile"_q,
		u"profile/AppData"_q,
		u"profile/AppData/Local"_q,
		u"profile/AppData/Roaming"_q,
	}) {
		const auto path = relative.isEmpty() ? root : root + '/' + relative;
		const auto existing = QFileInfo(path);
		if (IsRedirected(path)
			|| (existing.exists()
				&& existing.canonicalFilePath().compare(path, Qt::CaseInsensitive))) {
			return PortableError(path);
		}
		if (!QDir().mkpath(path)
			|| IsRedirected(path)
			|| QDir(path).canonicalPath().compare(path, Qt::CaseInsensitive)) {
			return PortableError(path);
		}
		auto probe = QTemporaryFile(path + u"/.rovegram-write-XXXXXX"_q);
		if (!probe.open() || probe.write("rovegram") != 8 || !probe.flush()) {
			return PortableError(path);
		}
	}
	const auto setPath = [&](const wchar_t *name, const QString &relative) {
		const auto path = QDir::toNativeSeparators(root + '/' + relative);
		return SetEnvironmentVariableW(name, path.toStdWString().c_str())
			&& !_wputenv_s(name, path.toStdWString().c_str());
	};
	if (!setPath(L"TEMP", u"temp"_q)
		|| !setPath(L"TMP", u"temp"_q)
		|| !setPath(L"USERPROFILE", u"profile"_q)
		|| !setPath(L"APPDATA", u"profile/AppData/Roaming"_q)
		|| !setPath(L"LOCALAPPDATA", u"profile/AppData/Local"_q)) {
		return PortableError(root);
	}
	cForceWorkingDir(root);
	QSettings::setDefaultFormat(QSettings::IniFormat);
	QSettings::setPath(QSettings::IniFormat, QSettings::UserScope,
		root + u"/settings"_q);
	QSettings::setPath(QSettings::IniFormat, QSettings::SystemScope,
		root + u"/settings"_q);
	QCoreApplication::setAttribute(Qt::AA_DisableShaderDiskCache);
	// Keep file-picker history in the portable QSettings store and avoid
	// invoking shell extensions with their own profile caches.
	QCoreApplication::setAttribute(Qt::AA_DontUseNativeDialogs);
	return true;
}

} // namespace Platform
