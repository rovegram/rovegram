#include "platform/win/rovegram_layout.h"

#include <QtCore/QDir>
#include <QtCore/QDirIterator>
#include <QtCore/QFile>
#include <QtCore/QFileInfo>
#include <QtCore/QJsonArray>
#include <QtCore/QJsonDocument>
#include <QtCore/QJsonObject>
#include <QtCore/QLockFile>
#include <QtCore/QSaveFile>
#include <QtCore/QThread>
#include <Windows.h>
#include <TlHelp32.h>
#include <winioctl.h>
#include <stdexcept>
#include <vector>

namespace Rovegram::Portable {
namespace {

void Require(bool value, const char *message) {
	if (!value) throw std::runtime_error(message);
}

bool Redirected(const QString &path) {
	const auto attributes = GetFileAttributesW(path.toStdWString().c_str());
	return attributes != INVALID_FILE_ATTRIBUTES && (attributes & FILE_ATTRIBUTE_REPARSE_POINT);
}

QString Checked(const QString &root, const QString &relative) {
	auto path = root;
	for (const auto &part : relative.split('/')) {
		Require(!part.isEmpty() && part != QStringLiteral(".") && part != QStringLiteral("..")
			&& !part.contains(':') && !part.contains('\\') && !part.endsWith('.') && !part.endsWith(' '), "Invalid migration path");
		path += '/' + part;
		Require(!Redirected(path), "A migration path is redirected");
	}
	return path;
}

void Save(const QString &path, const QJsonObject &object) {
	QSaveFile file(path);
	const auto bytes = QJsonDocument(object).toJson(QJsonDocument::Compact);
	Require(file.open(QIODevice::WriteOnly) && file.write(bytes) == bytes.size() && file.commit(), "Could not save migration journal");
}

QJsonObject Load(const QString &path) {
	QFile file(path);
	Require(file.open(QIODevice::ReadOnly) && file.size() < 4 * 1024 * 1024, "Could not read migration journal");
	auto error = QJsonParseError();
	const auto result = QJsonDocument::fromJson(file.readAll(), &error);
	Require(error.error == QJsonParseError::NoError && result.isObject(), "Invalid migration journal");
	return result.object();
}

bool AnotherClient(const QString &root, bool updater = false) {
	const auto snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
	Require(snapshot != INVALID_HANDLE_VALUE, "Could not check running clients");
	auto entry = PROCESSENTRY32W{ sizeof(PROCESSENTRY32W) };
	auto found = false;
	if (Process32FirstW(snapshot, &entry)) do {
		if (entry.th32ProcessID == GetCurrentProcessId()) continue;
		const auto name = QString::fromWCharArray(entry.szExeFile);
		if (updater ? !name.startsWith(QStringLiteral("installer-"), Qt::CaseInsensitive)
			: name.compare(QStringLiteral("rovegram.exe"), Qt::CaseInsensitive) != 0) continue;
		const auto process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, entry.th32ProcessID);
		if (!process) continue;
		auto path = std::wstring(32768, L'\0');
		auto size = DWORD(path.size());
		if (QueryFullProcessImageNameW(process, 0, path.data(), &size)) {
			const auto directory = QFileInfo(QString::fromWCharArray(path.data(), size)).absolutePath();
			found |= !directory.compare(updater ? root + QStringLiteral("/RovegramData/updates") : root, Qt::CaseInsensitive);
		}
		CloseHandle(process);
	} while (Process32NextW(snapshot, &entry));
	CloseHandle(snapshot);
	return found;
}

QJsonArray Junctions(const QString &source) {
	auto result = QJsonArray();
	QDirIterator iterator(source, QDir::AllEntries | QDir::Hidden | QDir::System | QDir::NoDotAndDotDot, QDirIterator::Subdirectories);
	while (iterator.hasNext()) {
		const auto path = iterator.next();
		if (!Redirected(path)) continue;
		const auto handle = CreateFileW(path.toStdWString().c_str(), 0, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
			nullptr, OPEN_EXISTING, FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS, nullptr);
		Require(handle != INVALID_HANDLE_VALUE, "Could not inspect directory junction");
		auto buffer = QByteArray(MAXIMUM_REPARSE_DATA_BUFFER_SIZE, '\0');
		auto size = DWORD(0);
		const auto ok = DeviceIoControl(handle, FSCTL_GET_REPARSE_POINT, nullptr, 0, buffer.data(), buffer.size(), &size, nullptr);
		CloseHandle(handle);
		Require(ok && size >= 16 && *reinterpret_cast<const DWORD*>(buffer.constData()) == IO_REPARSE_TAG_MOUNT_POINT,
			"Unsupported redirected user-data entry; original data was not moved");
		const auto fields = reinterpret_cast<const WORD*>(buffer.constData() + 8);
		Require(16 + fields[0] + fields[1] <= size && !(fields[0] % 2) && !(fields[1] % 2), "Invalid directory junction");
		auto target = QString::fromWCharArray(reinterpret_cast<const wchar_t*>(buffer.constData() + 16 + fields[0]), fields[1] / 2);
		if (target.startsWith(QStringLiteral("\\??\\"))) target.remove(0, 4);
		target = QDir::fromNativeSeparators(target);
		Require(target.startsWith(source + '/', Qt::CaseInsensitive), "User-data junction points outside this installation");
		result.append(QJsonObject{ {"path", QDir(source).relativeFilePath(path)}, {"target", QDir(source).relativeFilePath(target)} });
	}
	return result;
}

void RepairJunction(const QString &root, const QJsonObject &entry) {
	const auto relative = entry.value("path").toString();
	const auto parent = Checked(root, QFileInfo(relative).path());
	const auto name = QFileInfo(relative).fileName();
	Require(!name.isEmpty() && !name.contains(':') && !name.contains('\\'), "Invalid junction name");
	const auto path = parent + '/' + name;
	const auto target = QDir::toNativeSeparators(Checked(root, entry.value("target").toString()));
	Require(Redirected(path), "Migrated junction is missing");
	const auto substitute = QStringLiteral("\\??\\") + target;
	const auto text = substitute + QChar(0) + target + QChar(0);
	auto buffer = QByteArray(16 + text.size() * 2, '\0');
	*reinterpret_cast<DWORD*>(buffer.data()) = IO_REPARSE_TAG_MOUNT_POINT;
	*reinterpret_cast<WORD*>(buffer.data() + 4) = WORD(buffer.size() - 8);
	auto fields = reinterpret_cast<WORD*>(buffer.data() + 8);
	fields[0] = 0; fields[1] = WORD(substitute.size() * 2);
	fields[2] = WORD((substitute.size() + 1) * 2); fields[3] = WORD(target.size() * 2);
	memcpy(buffer.data() + 16, text.utf16(), text.size() * 2);
	const auto handle = CreateFileW(path.toStdWString().c_str(), GENERIC_WRITE, 0, nullptr, OPEN_EXISTING,
		FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS, nullptr);
	Require(handle != INVALID_HANDLE_VALUE, "Close other Rovegram windows before retrying migration");
	auto written = DWORD(0);
	const auto ok = DeviceIoControl(handle, FSCTL_SET_REPARSE_POINT, buffer.data(), buffer.size(), nullptr, 0, &written, nullptr);
	CloseHandle(handle);
	Require(ok, "Could not update portable browser junction");
}

} // namespace

QString UpdateDirectory(const QString &root) {
	return root + (QFileInfo::exists(root + QStringLiteral("/RovegramData"))
		? QStringLiteral("/RovegramData/updates") : QStringLiteral("/tupdates"));
}

bool LegacyUpdatePending(const QString &root) {
	return QFileInfo::exists(root + QStringLiteral("/RovegramData/updates/transaction.json"));
}

bool LegacyUpdaterRunning(const QString &root) { return AnotherClient(root, true); }

QString RebaseUserPath(const QString &root, const QString &path) {
	const auto base = QDir(root).absolutePath();
	const auto legacy = base + QStringLiteral("/RovegramData");
	const auto normalized = QDir::cleanPath(QDir::fromNativeSeparators(path));
	if (!QFileInfo::exists(legacy) && (normalized.startsWith(legacy + '/', Qt::CaseInsensitive)
		|| !normalized.compare(legacy, Qt::CaseInsensitive))) {
		return base + QStringLiteral("/tdata/rovegram") + normalized.mid(legacy.size());
	}
	return path;
}

QString PrepareLayout(const QString &root, QString *error) {
	try {
		Require(!Redirected(root), "Portable root is redirected");
		// Native relaunch inherits the old data folder as its working directory.
		// Release that directory handle before trying to rename the data tree.
		Require(QDir::setCurrent(root), "Could not enter the portable program directory");
		const auto legacy = Checked(root, QStringLiteral("RovegramData"));
		const auto data = Checked(root, QStringLiteral("tdata/rovegram"));
		const auto updates = Checked(root, QStringLiteral("tupdates"));
		if (LegacyUpdatePending(root)) return legacy;
		Require(QDir().mkpath(updates), "Could not create update directory");
		QLockFile lock(updates + QStringLiteral("/layout-migration.lock"));
		Require(lock.tryLock(0), "Another layout migration is running");
		const auto journalPath = Checked(root, QStringLiteral("tupdates/layout-migration.json"));
		const auto required = QFileInfo::exists(legacy) || QFileInfo::exists(root + QStringLiteral("/rovegram-build.json"))
			|| QFileInfo::exists(root + QStringLiteral("/runtime"));
		if (!required && !QFileInfo::exists(journalPath)) {
			Require(QDir().mkpath(data), "Could not create portable data directory");
			return data;
		}
		for (auto attempt = 0; attempt != 30 && (AnotherClient(root) || LegacyUpdaterRunning(root)); ++attempt) QThread::msleep(100);
		Require(!AnotherClient(root) && !LegacyUpdaterRunning(root), "Close the other Rovegram instance before moving its data");
		auto journal = QJsonObject();
		if (QFileInfo::exists(journalPath)) {
			journal = Load(journalPath);
			Require(journal.value("layoutVersion").toInt() == 2, "Unknown migration journal");
		} else {
			Require(!QFileInfo::exists(legacy) || !QFileInfo::exists(data), "Both old and new account directories exist; neither was changed");
			auto moves = QJsonArray();
			const auto add = [&](const QString &from, const QString &to) {
				moves.append(QJsonObject{ {"from", from}, {"to", to} });
			};
			if (QFileInfo::exists(legacy)) add(QStringLiteral("RovegramData"), QStringLiteral("tdata/rovegram"));
			if (QFileInfo::exists(legacy + QStringLiteral("/updates")))
				add(QStringLiteral("tdata/rovegram/updates"), QStringLiteral("tupdates/legacy-20011"));
			if (QFileInfo::exists(root + QStringLiteral("/runtime/translation")))
				add(QStringLiteral("runtime/translation"), QStringLiteral("tdata/rovegram/translation/runtime"));
			for (const auto name : { "icons", "notices", "manifest.json", "rovegram-build.json", "LICENSE.txt", "UPSTREAM-NOTICE.txt", "使用说明.txt" }) {
				const auto part = QString::fromUtf8(name);
				if (QFileInfo::exists(Checked(root, part))) add(part, QStringLiteral("tdata/rovegram/legacy-distribution/") + part);
			}
			journal = { {"layoutVersion", 2}, {"moves", moves}, {"junctions", QFileInfo::exists(legacy) ? Junctions(legacy) : QJsonArray()} };
			Save(journalPath, journal);
		}
		for (const auto value : journal.value("moves").toArray()) {
			const auto entry = value.toObject();
			const auto from = Checked(root, entry.value("from").toString());
			const auto to = Checked(root, entry.value("to").toString());
			const auto sourceExists = QFileInfo::exists(from);
			const auto targetExists = QFileInfo::exists(to);
			Require(sourceExists != targetExists, "Migration source or destination is ambiguous; data was retained");
			if (sourceExists) {
				Require(QDir().mkpath(QFileInfo(to).absolutePath()), "Could not create migration destination");
				Require(MoveFileExW(from.toStdWString().c_str(), to.toStdWString().c_str(), MOVEFILE_WRITE_THROUGH),
					"Close other Rovegram windows and retry; migration data was retained");
			}
		}
		for (const auto value : journal.value("junctions").toArray()) RepairJunction(data, value.toObject());
		const auto oldRuntime = Checked(root, QStringLiteral("runtime"));
		if (QDir(oldRuntime).exists()) Require(QDir().rmdir(oldRuntime), "Unexpected files remain in the old runtime directory");
		Require(QDir().mkpath(data), "Could not create portable data directory");
		journal.insert("state", "complete");
		Save(Checked(root, QStringLiteral("tupdates/layout-migration-complete.json")), journal);
		Require(QFile::remove(journalPath), "Could not finalize layout migration");
		return data;
	} catch (const std::exception &exception) {
		if (error) *error = QString::fromUtf8(exception.what());
		return {};
	}
}

} // namespace Rovegram::Portable
