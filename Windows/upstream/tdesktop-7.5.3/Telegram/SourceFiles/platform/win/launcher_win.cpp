/*
This file is part of Telegram Desktop,
the official desktop application for the Telegram messaging service.

For license and copyright information please follow this link:
https://github.com/telegramdesktop/tdesktop/blob/master/LEGAL
*/
#include "platform/win/launcher_win.h"

#include "core/crash_reports.h"
#include "core/update_checker.h"
#include "base/platform/base_platform_file_utilities.h"
#include "platform/win/update_install_win.h"

#include <QtCore/QDateTime>
#include <QtCore/QDir>
#include <QtCore/QFile>

#include <windows.h>
#include <shellapi.h>


namespace Platform {

Launcher::Launcher(int argc, char *argv[])
: Core::Launcher(argc, argv) {
}

int Launcher::exec() {
#ifndef ROVEGRAM_PORTABLE
	const auto native = readArgumentsHook(0, nullptr);
	if (const auto result = InstallUpdateIfRequested(
			native ? *native : arguments())) {
		return *result;
	}
#endif // ROVEGRAM_PORTABLE
	return Core::Launcher::exec();
}

void Launcher::initHook() {
}

std::optional<QStringList> Launcher::readArgumentsHook(
		int argc,
		char *argv[]) const {
	auto count = 0;
	if (const auto list = CommandLineToArgvW(GetCommandLine(), &count)) {
		const auto guard = gsl::finally([&] { LocalFree(list); });
		if (count > 0) {
			auto result = QStringList();
			result.reserve(count);
			for (auto i = 0; i != count; ++i) {
				result.push_back(QString::fromWCharArray(list[i]));
			}
			return result;
		}
	}
	return std::nullopt;
}

bool Launcher::launchUpdater(UpdaterLaunch action) {
	if (cExeName().isEmpty()) {
		return false;
	}
	if (action == UpdaterLaunch::PerformUpdate) {
		_updating = true;
		switch (Core::prepareReadyUpdate()) {
		case Core::ReadyUpdateInstall::Failed:
			return relaunchAfterUpdate(false);
		case Core::ReadyUpdateInstall::Protected:
			return installProtectedUpdate();
		case Core::ReadyUpdateInstall::Unpacked:
			break;
		}
	}

	const auto binaryPath = (action == UpdaterLaunch::JustRelaunch)
		? (cExeDir() + cExeName())
		: (cExeDir() + u"Updater.exe"_q);

	auto argumentsList = QStringList();
	const auto pushArgument = [&](const QString &argument) {
		argumentsList.push_back(argument.trimmed());
	};
	if (cLaunchMode() == LaunchModeAutoStart) {
		pushArgument(u"-autostart"_q);
	}
	if (cStartInTray()) {
		pushArgument(u"-startintray"_q);
	}
	if (customWorkingDir()) {
		pushArgument(u"-workdir"_q);
		pushArgument('"' + cWorkingDir() + '"');
	}
	if (cDataFile() != u"data"_q) {
		pushArgument(u"-key"_q);
		pushArgument('"' + cDataFile() + '"');
	}

	if (action == UpdaterLaunch::JustRelaunch) {
		if (!_updating || _updateFailed) {
			pushArgument(u"-noupdate"_q);
		}
		if (cRestartingToSettings()) {
			pushArgument(u"-tosettings"_q);
		}
	} else {
		pushArgument(u"-update"_q);
		auto created = FILETIME();
		auto exited = FILETIME();
		auto kernel = FILETIME();
		auto user = FILETIME();
		if (GetProcessTimes(GetCurrentProcess(), &created, &exited, &kernel, &user)) {
			// WHY: Application and storage destruction precede this call, so
			// the updater can terminate us if remaining process teardown hangs.
			const auto creationTime = (quint64(created.dwHighDateTime) << 32)
				| created.dwLowDateTime;
			pushArgument(u"-finishprocess"_q);
			pushArgument(QString::number(GetCurrentProcessId()));
			pushArgument(QString::number(creationTime));
		} else {
			const auto error = GetLastError();
			LOG(("Update Error: could not query process creation time: %1"
				).arg(error));
		}
		pushArgument(u"-exename"_q);
		pushArgument('"' + cExeName() + '"');
	}
	return launch(binaryPath, argumentsList);
}

bool Launcher::installProtectedUpdate() {
	const auto executable = cExeDir() + cExeName();
	const auto package = ReadyUpdatePackagePath(cWorkingDir());
	const auto parameters = u"-installupdate \""_q
		+ QDir::toNativeSeparators(package)
		+ '"'
		+ (cInstallBetaVersion() ? u" -beta"_q : QString());
	const auto nativeExecutable = QDir::toNativeSeparators(
		executable).toStdWString();
	const auto nativeDirectory = QDir::toNativeSeparators(
		cExeDir()).toStdWString();
	const auto nativeParameters = parameters.toStdWString();

	DEBUG_LOG(("Application Info: installing with privilege %1 %2"
		).arg(executable
		).arg(parameters));
	Logs::closeMain();
	CrashReports::Finish();

	auto info = SHELLEXECUTEINFOW();
	info.cbSize = sizeof(info);
	info.fMask = SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC;
	info.lpVerb = L"runas";
	info.lpFile = nativeExecutable.c_str();
	info.lpParameters = nativeParameters.c_str();
	info.lpDirectory = nativeDirectory.c_str();
	info.nShow = SW_SHOWNORMAL;
	auto installed = false;
	if (ShellExecuteExW(&info) && info.hProcess) {
		const auto process = info.hProcess;
		const auto guard = gsl::finally([&] { CloseHandle(process); });
		auto code = DWORD(1);
		installed = (WaitForSingleObject(process, INFINITE) == WAIT_OBJECT_0)
			&& GetExitCodeProcess(process, &code)
			&& (code == 0);
	}
	return relaunchAfterUpdate(installed);
}

bool Launcher::relaunchAfterUpdate(bool installed) {
	base::Platform::DeleteDirectory(cWorkingDir() + u"tupdates"_q);
	_updateFailed = !installed;
	return launchUpdater(UpdaterLaunch::JustRelaunch);
}

bool Launcher::launch(
		const QString &binaryPath,
		const QStringList &argumentsList) {
	const auto convertPath = [](const QString &path) {
		return QDir::toNativeSeparators(path).toStdWString();
	};
	const auto nativeBinaryPath = convertPath(binaryPath);
	const auto nativeWorkingDir = convertPath(cWorkingDir());
	const auto arguments = argumentsList.join(' ');

	DEBUG_LOG(("Application Info: executing %1 %2"
		).arg(binaryPath
		).arg(arguments
		));

	Logs::closeMain();
	CrashReports::Finish();

	const auto hwnd = HWND(0);
	const auto result = ShellExecute(
		hwnd,
		nullptr,
		nativeBinaryPath.c_str(),
		arguments.toStdWString().c_str(),
		nativeWorkingDir.empty() ? nullptr : nativeWorkingDir.c_str(),
		SW_SHOWNORMAL);
	if (int64(result) < 32) {
		DEBUG_LOG(("Application Error: failed to execute %1, working directory: '%2', result: %3"
			).arg(binaryPath
			).arg(cWorkingDir()
			).arg(int64(result)
			));
		return false;
	}
	return true;
}

} // namespace Platform
