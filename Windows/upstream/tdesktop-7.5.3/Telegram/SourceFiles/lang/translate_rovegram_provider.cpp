#include "lang/translate_rovegram_provider.h"

#include "core/rovegram_settings.h"
#include "lang/translate_mtproto_provider.h"
#include "lang/translate_rovegram_models.h"
#include "lang/translate_rovegram_runtime.h"
#include "main/main_session.h"
#include <QtCore/QCoreApplication>
#include <QtCore/QDir>
#include <QtCore/QJsonDocument>
#include <QtCore/QJsonObject>
#include <QtCore/QJsonArray>
#include <QtCore/QProcess>
#include <QtCore/QPointer>
#include <QtCore/QTimer>
#include <deque>
#include <map>

#include "lang/translate_rovegram_provider_impl.h"

namespace Rovegram {

QString TranslationRuntime() {
	return TranslationData() + u"/runtime"_q;
}
QString TranslationData() { return cWorkingDir() + u"translation"_q; }
void ConfigureTranslationProcess(QProcess &process, const QStringList &arguments) {
	const auto runtime = TranslationRuntime();
	QDir().mkpath(TranslationData());
	process.setProgram(runtime + u"/python/python.exe"_q);
	process.setArguments(QStringList{ u"-B"_q, TranslationAssets() + u"/worker.py"_q,
		u"--data"_q, TranslationData() } + arguments);
	process.setWorkingDirectory(TranslationData());
	auto environment = QProcessEnvironment::systemEnvironment();
	environment.insert(u"PYTHONDONTWRITEBYTECODE"_q, u"1"_q);
	environment.insert(u"PYTHONUTF8"_q, u"1"_q);
	environment.insert(u"OMP_NUM_THREADS"_q, u"2"_q);
	environment.insert(u"OPENBLAS_NUM_THREADS"_q, u"1"_q);
	environment.insert(u"TEMP"_q, TranslationData());
	environment.insert(u"TMP"_q, TranslationData());
	process.setProcessEnvironment(environment);
}
std::unique_ptr<Ui::TranslateProvider> CreateNewsTranslator(
		not_null<Main::Session*> session) {
	return std::make_unique<TranslationDetails::Provider>(session, false, true);
}

std::unique_ptr<Ui::TranslateProvider> CreateTranslateProvider(not_null<Main::Session*> session, bool fullChat) {
	return std::make_unique<TranslationDetails::Provider>(session, fullChat);
}
} // namespace Rovegram
