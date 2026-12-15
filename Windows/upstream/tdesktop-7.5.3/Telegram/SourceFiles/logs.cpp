/*
This file is part of Telegram Desktop,
the official desktop application for the Telegram messaging service.

For license and copyright information please follow this link:
https://github.com/telegramdesktop/tdesktop/blob/master/LEGAL
*/
#include "logs.h"

#include "core/crash_reports.h"
#include "core/launcher.h"
#include "platform/platform_specific.h"

#include <QtCore/QTemporaryFile>

namespace Logs {
namespace {

bool Ready = false;

bool CanWriteData() {
	QTemporaryFile probe(cWorkingDir() + u".write-XXXXXX"_q);
	return probe.open();
}

[[maybe_unused]] void MoveOldDataFiles(const QString &wasDir) {
	if (wasDir.isEmpty()) {
		return;
	}
	QFile data(wasDir + "data");
	QFile config(wasDir + "data_config");
	QFile extra(wasDir + "tdata/config");
	if (!data.exists() || !config.exists()
		|| QFileInfo::exists(cWorkingDir() + "data")
		|| QFileInfo::exists(cWorkingDir() + "data_config")
		|| !data.copy(cWorkingDir() + "data")
		|| !config.copy(cWorkingDir() + "data_config")) {
		return;
	}
	if (extra.exists()) {
		QDir().mkpath(cWorkingDir() + "tdata");
		if (!extra.copy(cWorkingDir() + "tdata/config")) {
			return;
		}
		extra.remove();
	}
	data.remove();
	config.remove();
	QDir().rmdir(wasDir + "tdata");
}

} // namespace

void SetDebugEnabled(bool) {}
bool DebugEnabled() { return false; }
bool WritingEntry() { return false; }

void start() {
	Assert(!Ready);
	auto &launcher = Core::Launcher::Instance();
	if (!launcher.checkPortableVersionFolder()) {
		return;
	}
	if (cWorkingDir().isEmpty()) {
#if (!defined Q_OS_WIN && !defined _DEBUG) || defined Q_OS_WINRT || defined OS_WIN_STORE || defined OS_MAC_STORE
		cForceWorkingDir(psAppDataPath());
#else
		cForceWorkingDir(cExeDir());
		if (!CanWriteData()) {
			cForceWorkingDir(psAppDataPath());
		}
#endif
	}
	(void)launcher.validateCustomWorkingDir();
#ifndef Q_OS_WINRT
	QDir::setCurrent(cWorkingDir());
#endif
	QDir().mkpath(cWorkingDir() + u"tdata"_q);
	launcher.workingFolderReady();
	(void)CrashReports::StartCatching();
	if (!CanWriteData()) {
		return;
	}
	Ready = true;
#ifdef Q_OS_WIN
	if (cWorkingDir() == psAppDataPath()) { // fix old "Telegram Win (Unofficial)" version
		MoveOldDataFiles(psAppDataPathOld());
	}
#elif !defined Q_OS_MACOS && !defined _DEBUG // fix first version
	MoveOldDataFiles(launcher.initialWorkingDir());
#endif
}

void finish() {
	CrashReports::FinishCatching();
	Ready = false;
}

bool started() { return Ready; }
bool instanceChecked() { return Ready; }
void closeMain() {}
void writeMain(const QString &) {}
void writeDebug(const QString &) {}
void writeMtp(int32, const QString &) {}
QString full() { return {}; }

} // namespace Logs
