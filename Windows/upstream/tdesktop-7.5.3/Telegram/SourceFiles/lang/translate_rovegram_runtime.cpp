#include "lang/translate_rovegram_runtime.h"

#include "lang/translate_rovegram_provider.h"
#include <QtCore/QCoreApplication>
#include <QtCore/QCryptographicHash>
#include <QtCore/QDateTime>
#include <QtCore/QDir>
#include <QtCore/QFile>
#include <QtCore/QJsonDocument>
#include <QtCore/QJsonObject>
#include <QtCore/QPointer>
#include <QtCore/QProcess>
#include <QtCore/QTimer>
#include <Windows.h>
#include <algorithm>
#include <vector>

namespace Rovegram {
namespace {

struct Waiter {
	QPointer<QObject> context;
	std::function<void(bool)> done;
	std::function<void(qint64, qint64)> progress;
};

class Runtime final : public QObject {
public:
	Runtime() : QObject(QCoreApplication::instance()) {
		_process.setCreateProcessArgumentsModifier([](QProcess::CreateProcessArguments *args) { args->flags |= CREATE_NO_WINDOW; });
		QObject::connect(&_process, &QProcess::readyReadStandardOutput, this, [=] { read(); });
		QObject::connect(&_process, &QProcess::readyReadStandardError, this, [=] { _process.readAllStandardError(); });
		QObject::connect(&_process, qOverload<int, QProcess::ExitStatus>(&QProcess::finished), this,
			[=](int code, QProcess::ExitStatus status) { read(); finish(!code && status == QProcess::NormalExit && _reported && TranslationRuntimeReady()); });
		QObject::connect(&_process, &QProcess::errorOccurred, this, [=](QProcess::ProcessError error) {
			if (error == QProcess::FailedToStart) finish(false);
		});
	}
	~Runtime() {
		_process.disconnect(this);
		_process.kill();
		_process.waitForFinished(2000);
	}
	void ensure(QObject *context, std::function<void(bool)> done, std::function<void(qint64, qint64)> progress) {
		if (QDir(QCoreApplication::applicationDirPath() + u"/RovegramData"_q).exists()) {
			QTimer::singleShot(0, context, [done = std::move(done)] { done(false); });
			return;
		}
		if (TranslationRuntimeReady()) { QTimer::singleShot(0, context, [done = std::move(done)] { done(true); }); return; }
		if (_retryAfter > QDateTime::currentMSecsSinceEpoch()) { QTimer::singleShot(0, context, [done = std::move(done)] { done(false); }); return; }
		_waiters.push_back({ context, std::move(done), std::move(progress) });
		if (_running) return;
		_running = true;
		_reported = false;
		_buffer.clear();
		const auto root = QCoreApplication::applicationDirPath();
		_process.setProgram(root + u"/rovetranslation.exe"_q);
		_process.setArguments({ u"--translation-runtime"_q, u"--root"_q, root });
		QDir().mkpath(TranslationData());
		_process.setWorkingDirectory(TranslationData());
		_process.start();
	}
	void cancel(QObject *context) {
		std::erase_if(_waiters, [=](const Waiter &waiter) { return !waiter.context || waiter.context == context; });
		if (_waiters.empty() && _running) {
			_process.blockSignals(true);
			_process.kill();
			_process.waitForFinished(2000);
			_process.blockSignals(false);
			_running = false;
		}
	}
private:
	void read() {
		_buffer += _process.readAllStandardOutput();
		if (_buffer.size() > 1024 * 1024) { _process.kill(); return; }
		while (_buffer.contains('\n')) {
			const auto position = _buffer.indexOf('\n');
			const auto object = QJsonDocument::fromJson(_buffer.left(position)).object();
			_buffer.remove(0, position + 1);
			_reported |= object.value(u"status"_q).toString() == u"ready"_q;
			const auto received = object.value(u"bytes"_q).toInteger();
			const auto total = object.value(u"total"_q).toInteger();
			if (!total) continue;
			for (const auto &waiter : _waiters) {
				if (waiter.context && waiter.progress) {
					QTimer::singleShot(0, waiter.context, [callback = waiter.progress, received, total] { callback(received, total); });
				}
			}
		}
	}
	void finish(bool success) {
		if (!_running) return;
		_running = false;
		if (!success) _retryAfter = QDateTime::currentMSecsSinceEpoch() + 5000;
		const auto waiters = std::exchange(_waiters, {});
		for (const auto &waiter : waiters) {
			if (waiter.context) QTimer::singleShot(0, waiter.context, [callback = waiter.done, success] { callback(success); });
		}
	}
	QProcess _process;
	QByteArray _buffer;
	std::vector<Waiter> _waiters;
	qint64 _retryAfter = 0;
	bool _running = false;
	bool _reported = false;
};

Runtime &Instance() {
	static QPointer<Runtime> instance;
	if (!instance) instance = new Runtime();
	return *instance;
}

} // namespace

QString TranslationAssets() {
	return QCoreApplication::applicationDirPath() + u"/modules/rovegram/translation"_q;
}

bool TranslationRuntimeReady() {
	QFile marker(TranslationRuntime() + u"/ready.sha256"_q);
	QFile inventory(TranslationAssets() + u"/runtime-files.json"_q);
	return marker.open(QIODevice::ReadOnly) && marker.size() == 64
		&& inventory.open(QIODevice::ReadOnly) && inventory.size() < 4 * 1024 * 1024
		&& marker.readAll() == QCryptographicHash::hash(inventory.readAll(), QCryptographicHash::Sha256).toHex()
		&& QFile::exists(TranslationRuntime() + u"/python/python.exe"_q);
}

void EnsureTranslationRuntime(QObject *context, std::function<void(bool)> done, std::function<void(qint64, qint64)> progress) {
	Instance().ensure(context, std::move(done), std::move(progress));
}

void CancelTranslationRuntime(QObject *context) { Instance().cancel(context); }

} // namespace Rovegram
