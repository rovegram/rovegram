#include "lang/translate_rovegram_install.h"

#include <QtCore/QCryptographicHash>
#include <QtCore/QDir>
#include <QtCore/QDirIterator>
#include <QtCore/QEventLoop>
#include <QtCore/QElapsedTimer>
#include <QtCore/QFile>
#include <QtCore/QFileInfo>
#include <QtCore/QJsonArray>
#include <QtCore/QJsonDocument>
#include <QtCore/QJsonObject>
#include <QtCore/QLockFile>
#include <QtCore/QProcess>
#include <QtCore/QSaveFile>
#include <QtCore/QSet>
#include <QtCore/QStorageInfo>
#include <QtCore/QTimer>
#include <QtCore/private/qzipreader_p.h>
#include <QtNetwork/QNetworkAccessManager>
#include <QtNetwork/QNetworkReply>
#include <Windows.h>
#include <cstdio>
#include <stdexcept>

namespace Rovegram {
namespace {

void Require(bool value, const char *message) {
	if (!value) throw std::runtime_error(message);
}

QString Safe(const QString &root, const QString &relative) {
	auto path = root;
	Require(!QDir::isAbsolutePath(relative), "Invalid component path");
	for (const auto &part : relative.split('/')) {
		Require(!part.isEmpty() && part != QStringLiteral(".") && part != QStringLiteral("..") && !part.contains(':')
			&& !part.contains('\\') && !part.endsWith('.') && !part.endsWith(' '), "Unsafe component path");
		path += '/' + part;
		const auto attributes = GetFileAttributesW(path.toStdWString().c_str());
		Require(attributes == INVALID_FILE_ATTRIBUTES || !(attributes & FILE_ATTRIBUTE_REPARSE_POINT), "Redirected component path");
	}
	return path;
}

QByteArray Read(const QString &path) {
	QFile file(path);
	Require(file.open(QIODevice::ReadOnly) && file.size() <= 4 * 1024 * 1024, "Component metadata unavailable");
	return file.readAll();
}

QByteArray Hash(const QString &path) {
	QFile file(path);
	if (!file.open(QIODevice::ReadOnly)) return {};
	QCryptographicHash hash(QCryptographicHash::Sha256);
	return hash.addData(&file) ? hash.result().toHex() : QByteArray();
}

void Save(const QString &path, const QByteArray &bytes) {
	QSaveFile file(path);
	Require(file.open(QIODevice::WriteOnly) && file.write(bytes) == bytes.size() && file.commit(), "Could not save translation component");
}

void Emit(const QJsonObject &object) {
	const auto bytes = QJsonDocument(object).toJson(QJsonDocument::Compact) + '\n';
	std::fwrite(bytes.constData(), 1, bytes.size(), stdout);
	std::fflush(stdout);
}

bool Verify(const QString &python, const QJsonArray &files) {
	if (files.isEmpty() || files.size() > 10000) return false;
	for (const auto value : files) {
		const auto file = value.toObject();
		const auto path = Safe(python, file.value("path").toString());
		if (!QFileInfo(path).isFile() || QFileInfo(path).size() != file.value("bytes").toInteger(-1)
			|| Hash(path) != file.value("sha256").toString().toLatin1()) return false;
	}
	return true;
}

void Extract(const QString &archive, const QString &destination, const QSet<QString> &excluded, qint64 &expanded) {
	QZipReader reader(archive);
	const auto entries = reader.fileInfoList();
	Require(reader.status() == QZipReader::NoError && !entries.isEmpty() && entries.size() <= 10000, "Invalid component archive");
	auto names = QSet<QString>();
	for (const auto &entry : entries) {
		auto name = entry.filePath;
		if (name.endsWith('/')) name.chop(1);
		const auto path = Safe(destination, name);
		const auto key = name.normalized(QString::NormalizationForm_C).toCaseFolded();
		Require(!entry.isSymLink && (entry.isDir || entry.isFile) && !names.contains(key), "Unsafe component entry");
		names.insert(key);
		if (excluded.contains(name)) continue;
		Require(entry.size >= 0 && entry.size <= 128 * 1024 * 1024, "Component entry too large");
		expanded += entry.size;
		Require(expanded <= 512 * 1024 * 1024, "Expanded components exceed limit");
		Require(QDir().mkpath(entry.isDir ? path : QFileInfo(path).absolutePath()), "Could not create component directory");
		if (entry.isDir) continue;
		const auto bytes = reader.fileData(entry.filePath);
		Require(bytes.size() == entry.size && reader.status() == QZipReader::NoError, "Damaged component entry");
		Save(path, bytes);
	}
}

void Remove(const QString &root, const QString &name) {
	const auto path = Safe(root, name);
	QDirIterator iterator(path, QDir::AllEntries | QDir::Hidden | QDir::System | QDir::NoDotAndDotDot, QDirIterator::Subdirectories);
	while (iterator.hasNext()) Safe(root, QDir(root).relativeFilePath(iterator.next()));
	Require(!QFileInfo::exists(path) || QDir(path).removeRecursively(), "Could not reset incomplete component installation");
}

} // namespace

int InstallTranslationRuntime(const QString &root) {
	try {
		const auto assets = Safe(root, QStringLiteral("modules/rovegram/translation"));
		Require(!QFileInfo::exists(root + QStringLiteral("/RovegramData")), "Restart to finish portable data migration");
		const auto data = Safe(root, QStringLiteral("tdata/rovegram/translation"));
		Require(QDir().mkpath(data), "Could not create translation data directory");
		QLockFile lock(Safe(data, QStringLiteral("runtime-install.lock")));
		Require(lock.tryLock(0), "Another component installation is running");
		const auto inventory = Read(Safe(assets, QStringLiteral("runtime-files.json")));
		const auto files = QJsonDocument::fromJson(inventory).array();
		const auto identity = QCryptographicHash::hash(inventory, QCryptographicHash::Sha256).toHex();
		const auto runtime = Safe(data, QStringLiteral("runtime"));
		const auto python = Safe(runtime, QStringLiteral("python"));
		const auto bpe = Safe(python, QStringLiteral("Lib/site-packages/rove_bpe.py"));
		if (QFileInfo::exists(python) && !QFileInfo::exists(bpe)) {
			Require(QFile::copy(Safe(assets, QStringLiteral("rove_bpe.py")), bpe), "Could not prepare existing translation environment");
		}
		if (Verify(python, files)) {
			Save(Safe(runtime, QStringLiteral("ready.sha256")), identity);
			Emit({ {"status", "ready"}, {"reused", true} });
			return 0;
		}
		Require(QStorageInfo(data).bytesAvailable() >= 768LL * 1024 * 1024, "Not enough disk space for translation environment");
		const auto metadata = QJsonDocument::fromJson(Read(Safe(assets, QStringLiteral("dependencies.lock.json")))).object();
		auto artifacts = QJsonArray{ metadata.value("python") };
		for (const auto &value : metadata.value("wheels").toArray()) artifacts.append(value);
		Require(artifacts.size() > 1 && artifacts.size() <= 32, "Invalid translation dependency list");
		auto total = qint64(0);
		for (const auto value : artifacts) {
			const auto size = value.toObject().value("size").toInteger(-1);
			Require(size > 0 && size <= 128 * 1024 * 1024, "Invalid dependency size");
			total += size;
		}
		const auto downloads = Safe(data, QStringLiteral("runtime-downloads"));
		Require(QDir().mkpath(downloads), "Could not create component download directory");
		QNetworkAccessManager network;
		QElapsedTimer progressClock;
		progressClock.start();
		auto completed = qint64(0);
		for (const auto value : artifacts) {
			const auto item = value.toObject();
			const auto path = Safe(downloads, item.value("filename").toString());
			const auto size = item.value("size").toInteger();
			const auto sha = item.value("sha256").toString().toLatin1();
			const auto url = QUrl(item.value("url").toString());
			Require(url.scheme() == QStringLiteral("https") && url.userInfo().isEmpty()
				&& (url.host() == QStringLiteral("www.python.org") || url.host() == QStringLiteral("files.pythonhosted.org")), "Untrusted dependency origin");
			if (QFileInfo(path).size() != size || Hash(path) != sha) {
				QSaveFile output(path);
				Require(output.open(QIODevice::WriteOnly), "Could not start component download");
				QNetworkRequest request(url);
				request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
				request.setTransferTimeout(60000);
				const auto reply = network.get(request);
				QEventLoop loop;
				auto received = qint64(0);
				auto failed = false;
				const auto consume = [&] {
					const auto bytes = reply->readAll();
					received += bytes.size();
					if (received > size || output.write(bytes) != bytes.size()) { failed = true; reply->abort(); }
					if (progressClock.elapsed() >= 100 || received == size) {
						Emit({ {"status", "downloading"}, {"bytes", completed + received}, {"total", total} });
						progressClock.restart();
					}
				};
				QObject::connect(reply, &QNetworkReply::readyRead, &loop, consume);
				QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
				loop.exec();
				consume();
				const auto ok = !failed && reply->error() == QNetworkReply::NoError
					&& reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 200 && received == size;
				delete reply;
				Require(ok && output.commit(), "Translation environment download failed; retry when connected");
				if (Hash(path) != sha) { QFile::remove(path); throw std::runtime_error("Translation dependency checksum mismatch"); }
			}
			completed += size;
			Emit({ {"status", "downloading"}, {"bytes", completed}, {"total", total} });
		}
		Emit({ {"status", "installing"} });
		Remove(data, QStringLiteral("runtime-stage"));
		const auto stage = Safe(data, QStringLiteral("runtime-stage"));
		Require(QDir().mkpath(stage), "Could not stage translation environment");
		auto expanded = qint64(0);
		auto excluded = QSet<QString>();
		for (const auto value : metadata.value("excluded").toArray()) excluded.insert(value.toString());
		for (auto i = 0; i != artifacts.size(); ++i) {
			const auto archive = Safe(downloads, artifacts[i].toObject().value("filename").toString());
			Extract(archive, stage + (i ? QStringLiteral("/python/Lib/site-packages") : QStringLiteral("/python")), excluded, expanded);
		}
		Save(Safe(stage, QStringLiteral("python/python314._pth")), Read(Safe(assets, QStringLiteral("python314._pth"))));
		for (const auto &pair : { qMakePair(QStringLiteral("msvcp140.dll"), QStringLiteral("python/msvcp140.dll")),
			qMakePair(QStringLiteral("rove_bpe.py"), QStringLiteral("python/Lib/site-packages/rove_bpe.py")) }) {
			Require(QFile::copy(Safe(assets, pair.first), Safe(stage, pair.second)), "Could not install bundled translation helper");
		}
		Require(Verify(stage + QStringLiteral("/python"), files), "Installed environment does not match dependency inventory");
		Save(Safe(stage, QStringLiteral("ready.sha256")), identity);
		Remove(data, QStringLiteral("runtime-previous"));
		if (QFileInfo::exists(runtime)) Require(QDir().rename(runtime, data + QStringLiteral("/runtime-previous")), "Translation environment is in use");
		if (!QDir().rename(stage, runtime)) {
			QDir().rename(data + QStringLiteral("/runtime-previous"), runtime);
			throw std::runtime_error("Could not activate translation environment");
		}
		Remove(data, QStringLiteral("runtime-previous"));
		Remove(data, QStringLiteral("runtime-downloads"));
		Emit({ {"status", "ready"}, {"reused", false} });
		return 0;
	} catch (const std::exception &error) {
		Emit({ {"status", "error"}, {"reason", QString::fromUtf8(error.what())} });
		return 1;
	}
}

} // namespace Rovegram
