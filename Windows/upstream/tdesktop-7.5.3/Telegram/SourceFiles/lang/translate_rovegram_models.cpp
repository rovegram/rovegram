#include "lang/translate_rovegram_models.h"

#include "core/rovegram_settings.h"
#include "lang/lang_instance.h"
#include "lang/translate_rovegram_provider.h"
#include "lang/translate_rovegram_runtime.h"
#include "ui/boxes/choose_language_box.h"
#include <QtCore/QCoreApplication>
#include <QtCore/QFile>
#include <QtCore/QJsonArray>
#include <QtCore/QJsonDocument>
#include <QtCore/QJsonObject>
#include <QtCore/QMap>
#include <QtCore/QSettings>
#include <QtCore/QCryptographicHash>
#include <QtCore/QSet>
#include <QtCore/QPointer>
#include <QtCore/QRegularExpression>
#include <QtCore/QSaveFile>
#include <QtCore/QStorageInfo>
#include <QtCore/QTimer>

namespace Rovegram {
namespace {

QString Size(qint64 value) { return QString::number(value / 1048576., 'f', 1) + u" MB"_q; }

} // namespace

ModelManager &ModelManager::Instance() {
	static QPointer<ModelManager> instance;
	if (!instance) instance = new ModelManager(QCoreApplication::instance());
	return *instance;
}

ModelManager::ModelManager(QObject *parent) : QObject(parent) {
	_clock.start();
	QFile file(TranslationAssets() + u"/catalog.json"_q);
	if (file.open(QIODevice::ReadOnly)) {
		for (const auto value : QJsonDocument::fromJson(file.readAll()).array()) {
			const auto item = value.toObject();
			const auto from = item.value(u"from_code"_q).toString();
			const auto to = item.value(u"to_code"_q).toString();
			const auto code = from + '_' + to;
			if (!QRegularExpression(u"^[a-z]{2,3}_[a-z]{2,3}$"_q).match(code).hasMatch()) continue;
			const auto installed = QFile::exists(TranslationData() + u"/models/"_q + code + u"/rovegram-model.json"_q);
			_models.push_back({ code, from, to, item.value(u"from_name"_q).toString(),
				item.value(u"to_name"_q).toString(), installed ? ModelState::Installed : ModelState::Available, installed });
		}
	}
	QFile pending(TranslationData() + u"/model-tasks.json"_q);
	if (pending.open(QIODevice::ReadOnly)) {
		for (const auto value : QJsonDocument::fromJson(pending.readAll()).array()) {
			if (auto model = mutableModel(value.toString()); model && !model->installed) model->state = ModelState::Interrupted;
		}
	}
	QObject::connect(&_process, &QProcess::readyReadStandardOutput, this, [=] { read(); });
	QObject::connect(&_process, &QProcess::readyReadStandardError, this, [=] { _process.readAllStandardError(); });
	QObject::connect(&_process, qOverload<int, QProcess::ExitStatus>(&QProcess::finished), this,
		[=](int code, QProcess::ExitStatus) { finished(code); });
	QObject::connect(&_process, &QProcess::errorOccurred, this, [=](QProcess::ProcessError error) {
		if (error == QProcess::FailedToStart) {
			const auto serial = _serial;
			QTimer::singleShot(0, this, [=] { if (serial == _serial) finished(-1); });
		}
	});
	refresh();
}

ModelManager::~ModelManager() {
	CancelTranslationRuntime(this);
	_stopping = true;
	persist();
	_process.disconnect(this);
	_process.kill();
	_process.waitForFinished(1500);
}

const std::vector<TranslationModel> &ModelManager::models() const { return _models; }
const TranslationModel *ModelManager::find(const QString &code) const {
	const auto i = ranges::find(_models, code, &TranslationModel::code);
	return i == end(_models) ? nullptr : &*i;
}
TranslationModel *ModelManager::mutableModel(const QString &code) {
	const auto i = ranges::find(_models, code, &TranslationModel::code);
	return i == end(_models) ? nullptr : &*i;
}
rpl::producer<> ModelManager::changes() const { return rpl::single(rpl::empty) | rpl::then(_changes.events()); }
rpl::producer<> ModelManager::invalidations() const { return _invalidations.events(); }
bool ModelManager::busy() const { return !_jobs.empty(); }
QString ModelManager::summary() const {
	auto count = 0;
	auto bytes = qint64(0);
	for (const auto &model : _models) if (model.installed) { ++count; bytes += model.bytes; }
	return Text(u"已下载 ", u"Downloaded: ") + QString::number(count)
		+ (bytes ? u" · "_q + Size(bytes) : QString());
}

void ModelManager::install(const QString &code) {
	auto model = mutableModel(code);
	if (!model || model->installed) return;
	const auto storage = QStorageInfo(TranslationData());
	if (storage.isValid() && storage.bytesAvailable() < 128 * 1024 * 1024) {
		model->state = ModelState::Failed;
		_retryAfter[code] = _clock.elapsed() + 60000;
		model->error = Text(u"磁盘可用空间不足", u"Not enough disk space");
		_changes.fire({});
		return;
	}
	enqueue({ u"--install"_q, code });
}

bool ModelManager::ensureModels(const QStringList &codes) {
	if (codes.isEmpty() || codes.size() > 2) return false;
	// Validate the whole route before queueing either leg. A failed or cancelled
	// download must not be restarted by every pending message in a chat batch.
	for (const auto &code : codes) {
		const auto model = find(code);
		if (!model || model->state == ModelState::Removing
			|| (!model->installed && _retryAfter.value(code) > _clock.elapsed())) {
			return false;
		}
	}
	for (const auto &code : codes) install(code);
	return true;
}

QString ModelManager::contextKey(uint64 account, uint64 peer) {
	return QString::fromLatin1(QCryptographicHash::hash(
		QByteArray::number(account) + ':' + QByteArray::number(peer), QCryptographicHash::Sha256).toHex());
}

std::vector<QStringList> ModelManager::pendingRoutes(const QString &context) const {
	auto result = std::vector<QStringList>();
	for (const auto &route : _pendingRoutes.value(context)) {
		auto missing = QStringList();
		for (const auto &code : route) {
			const auto model = find(code);
			if (model && !model->installed && model->state != ModelState::Queued
				&& model->state != ModelState::Downloading && model->state != ModelState::Installing) missing.push_back(code);
		}
		if (!missing.empty() && !ranges::contains(result, missing)) result.push_back(std::move(missing));
	}
	return result;
}

QStringList ModelManager::pendingModels(const QString &context) const {
	auto result = QStringList();
	for (const auto &route : pendingRoutes(context)) for (const auto &code : route) {
		if (!result.contains(code)) result.push_back(code);
	}
	return result;
}

bool ModelManager::claimPrompt(const QString &context) {
	if (context.isEmpty() || pendingModels(context).empty()) return false;
	QSettings settings(TranslationData() + u"/download-consent.ini"_q, QSettings::IniFormat);
	const auto key = context + u"/prompted"_q;
	if (settings.value(key, false).toBool()) return false;
	settings.setValue(key, true);
	settings.sync();
	return settings.status() == QSettings::NoError;
}

void ModelManager::dismissPrompt(const QString &context) {
	QSettings settings(TranslationData() + u"/download-consent.ini"_q, QSettings::IniFormat);
	settings.setValue(context + u"/paused"_q, true);
	settings.sync();
}

void ModelManager::approveModels(const QString &context, const QStringList &codes) {
	// Only the exact route shown to the user is approved, never later arrivals.
	if (codes.empty() || codes.size() > 2) return;
	for (const auto &code : codes) if (!find(code)) return;
	for (const auto &code : codes) { _retryAfter.remove(code); install(code); }
	_changes.fire({});
}

bool ModelManager::requestModels(const QString &context, const QStringList &codes, bool eligible) {
	if (codes.empty() || codes.size() > 2 || _admitting) return false;
	auto occupied = QSet<QString>();
	for (const auto &model : _models) {
		if (model.installed || model.state == ModelState::Queued
			|| model.state == ModelState::Downloading || model.state == ModelState::Installing) occupied.insert(model.code);
	}
	auto additions = QSet<QString>();
	for (const auto &code : codes) {
		const auto model = find(code);
		if (!model || model->state == ModelState::Removing) return false;
		if (!occupied.contains(code)) additions.insert(code);
	}
	if (additions.empty()) return true;
	// Uncertain or very short text never causes a download or a prompt.
	if (!eligible || context.isEmpty()) return false;
	QSettings settings(TranslationData() + u"/download-consent.ini"_q, QSettings::IniFormat);
	const auto limit = Get(Option::AutoModels);
	const auto paused = settings.value(context + u"/paused"_q, false).toBool();
	const auto allowed = !paused && (!limit || occupied.size() + additions.size() <= limit);
	if (allowed) {
		_admitting = true; // Reserve the whole route before reentrant change notifications.
		const auto accepted = ensureModels(codes);
		_admitting = false;
		if (accepted) return true;
	}
	auto &routes = _pendingRoutes[context];
	if (!ranges::contains(routes, codes) && routes.size() < 128) {
		routes.push_back(codes);
		_changes.fire({});
	}
	return false;
}

void ModelManager::remove(const QString &code) {
	const auto model = find(code);
	if (model && model->installed) enqueue({ u"--remove"_q, code });
}

void ModelManager::enqueue(Job job) {
	if (ranges::any_of(_jobs, [&](const Job &item) { return item.code == job.code; })) return;
	if (auto model = mutableModel(job.code)) { model->state = ModelState::Queued; model->error.clear(); }
	const auto start = _jobs.empty();
	_jobs.push_back(std::move(job));
	persist();
	_changes.fire({});
	if (start) next();
}

void ModelManager::refresh() {
	if (!TranslationRuntimeReady()) return;
	if (ranges::any_of(_jobs, [](const Job &job) { return job.command == u"--list"_q; })) return;
	enqueue({ u"--list"_q, QString() });
}

void ModelManager::cancel(const QString &code) {
	const auto i = ranges::find(_jobs, code, &Job::code);
	if (i == end(_jobs)) return;
	_retryAfter[code] = _clock.elapsed() + 60000;
	if (i == begin(_jobs)) {
		CancelTranslationRuntime(this);
		_cancelled = true;
		if (_running && _process.state() != QProcess::NotRunning) _process.kill();
		else { _running = true; finished(0); }
	} else {
		_jobs.erase(i);
		if (auto model = mutableModel(code)) model->state = model->installed ? ModelState::Installed : ModelState::Available;
		persist();
		_changes.fire({});
	}
}

void ModelManager::next() {
	if (_jobs.empty() || _stopping || _running) return;
	_running = true;
	++_serial;
	const auto job = _jobs.front();
	_buffer.clear();
	_cancelled = _reported = false;
	if (auto model = mutableModel(job.code); model && job.command != u"--cleanup"_q) {
		model->state = job.command == u"--remove"_q ? ModelState::Removing : ModelState::Downloading;
		model->received = model->total = 0;
	}
	if (job.command == u"--remove"_q) _invalidations.fire({});
	const auto serial = _serial;
	if (job.command == u"--cleanup"_q && !TranslationRuntimeReady()) {
		_reported = true;
		QTimer::singleShot(0, this, [=] { if (serial == _serial) finished(0); });
		return;
	}
	EnsureTranslationRuntime(this, [=](bool ready) {
		if (serial != _serial || !_running) return;
		if (!ready) { finished(-1); return; }
		if (auto model = mutableModel(job.code)) model->received = model->total = 0;
		ConfigureTranslationProcess(_process, job.code.isEmpty()
			? QStringList{ job.command } : QStringList{ job.command, job.code });
		_process.start();
		_changes.fire({});
	}, [=](qint64 received, qint64 total) {
		if (serial != _serial || !_running) return;
		if (auto model = mutableModel(job.code)) {
			model->received = received;
			model->total = total;
			_changes.fire({});
		}
	});
	_changes.fire({});
}

void ModelManager::read() {
	_buffer += _process.readAllStandardOutput();
	if (_buffer.size() > 1024 * 1024) { _process.kill(); return; }
	while (_buffer.contains('\n')) {
		const auto end = _buffer.indexOf('\n');
		const auto result = QJsonDocument::fromJson(_buffer.left(end)).object();
		_buffer.remove(0, end + 1);
		const auto status = result.value(u"status"_q).toString();
		if (status == u"cleaned"_q) {
			_reported = true;
		} else if (result.contains(u"models"_q)) {
			for (const auto item : result.value(u"models"_q).toArray()) {
				const auto value = item.toObject();
				if (auto model = mutableModel(value.value(u"code"_q).toString())) {
					model->installed = value.value(u"installed"_q).toBool();
					model->bytes = qint64(value.value(u"bytes"_q).toDouble());
					if (model->state == ModelState::Available || model->state == ModelState::Installed)
						model->state = model->installed ? ModelState::Installed : ModelState::Available;
				}
			}
			_reported = true;
		} else if (auto model = mutableModel(result.value(u"code"_q).toString())) {
			if (status == u"downloading"_q) {
				model->received = qint64(result.value(u"bytes"_q).toDouble());
				model->total = qint64(result.value(u"total"_q).toDouble());
			} else if (status == u"installing"_q) {
				model->state = ModelState::Installing;
			} else if (status == u"installed"_q || status == u"removed"_q) {
				model->installed = (status == u"installed"_q);
				model->state = model->installed ? ModelState::Installed : ModelState::Available;
				_reported = true;
				// Installing a new direction must not cancel translations waiting
				// for it. The worker discovers new models on the next request.
				if (status == u"removed"_q) _invalidations.fire({});
			} else if (status == u"error"_q) {
				model->error = result.value(u"reason"_q).toString() == u"disk-full"_q
					? Text(u"磁盘可用空间不足", u"Not enough disk space")
					: Text(u"操作失败，请检查网络后重试", u"Operation failed. Check the connection and retry");
			}
		}
	}
	_changes.fire({});
}

void ModelManager::finished(int exitCode) {
	if (_stopping || _jobs.empty() || !_running) return;
	read();
	_running = false;
	const auto job = _jobs.front();
	_jobs.pop_front();
	if (auto model = mutableModel(job.code); model && job.command != u"--cleanup"_q) {
		if (_cancelled) model->state = model->installed ? ModelState::Installed : ModelState::Available;
		else if (exitCode || !_reported) {
			model->state = ModelState::Failed;
			_retryAfter[job.code] = _clock.elapsed() + 60000;
			if (model->error.isEmpty()) model->error = Text(u"操作未完成，点击重试", u"Operation did not finish. Retry");
		}
	}
	if (_cancelled && job.command == u"--install"_q) _jobs.push_front({ u"--cleanup"_q, job.code });
	persist();
	_changes.fire({});
	if (!_jobs.empty()) QTimer::singleShot(0, this, [=] { next(); });
	else if (_reported && job.command != u"--list"_q) refresh();
}

void ModelManager::persist() {
	auto array = QJsonArray();
	for (const auto &job : _jobs) if (job.command == u"--install"_q) array.append(job.code);
	QSaveFile file(TranslationData() + u"/model-tasks.json"_q);
	if (file.open(QIODevice::WriteOnly)) {
		file.write(QJsonDocument(array).toJson(QJsonDocument::Compact));
		if (!file.commit()) file.cancelWriting();
	}
}

QString ModelLanguageName(const QString &code, const QString &fallback) {
	if (!Lang::GetInstance().id().startsWith(u"zh"_q) && code != u"pb"_q && code != u"zt"_q) {
		const auto translated = Ui::LanguageNameTranslated(code == u"nb"_q ? u"no"_q : code);
		if (!translated.isEmpty()) return translated;
	}
	static const auto chinese = QMap<QString, QString>{
		{ u"zh"_q, u"简体中文"_q }, { u"en"_q, u"英语"_q }, { u"ja"_q, u"日语"_q },
		{ u"ko"_q, u"韩语"_q }, { u"fr"_q, u"法语"_q }, { u"de"_q, u"德语"_q },
		{ u"es"_q, u"西班牙语"_q }, { u"pt"_q, u"葡萄牙语"_q }, { u"ru"_q, u"俄语"_q },
		{ u"ar"_q, u"阿拉伯语"_q }, { u"it"_q, u"意大利语"_q }, { u"cs"_q, u"捷克语"_q },
		{ u"nl"_q, u"荷兰语"_q }, { u"pl"_q, u"波兰语"_q }, { u"tr"_q, u"土耳其语"_q },
		{ u"uk"_q, u"乌克兰语"_q }, { u"vi"_q, u"越南语"_q }, { u"th"_q, u"泰语"_q },
		{ u"id"_q, u"印度尼西亚语"_q }, { u"hi"_q, u"印地语"_q }, { u"fa"_q, u"波斯语"_q },
		{ u"sq"_q, u"阿尔巴尼亚语"_q }, { u"az"_q, u"阿塞拜疆语"_q }, { u"bg"_q, u"保加利亚语"_q },
		{ u"bn"_q, u"孟加拉语"_q }, { u"ca"_q, u"加泰罗尼亚语"_q }, { u"da"_q, u"丹麦语"_q },
		{ u"el"_q, u"希腊语"_q }, { u"eo"_q, u"世界语"_q }, { u"et"_q, u"爱沙尼亚语"_q },
		{ u"eu"_q, u"巴斯克语"_q }, { u"fi"_q, u"芬兰语"_q }, { u"ga"_q, u"爱尔兰语"_q },
		{ u"gl"_q, u"加利西亚语"_q }, { u"he"_q, u"希伯来语"_q }, { u"hu"_q, u"匈牙利语"_q },
		{ u"ky"_q, u"吉尔吉斯语"_q }, { u"lt"_q, u"立陶宛语"_q }, { u"lv"_q, u"拉脱维亚语"_q },
		{ u"ms"_q, u"马来语"_q }, { u"nb"_q, u"挪威语"_q }, { u"pb"_q, u"葡萄牙语（巴西）"_q },
		{ u"ro"_q, u"罗马尼亚语"_q }, { u"sk"_q, u"斯洛伐克语"_q }, { u"sl"_q, u"斯洛文尼亚语"_q },
		{ u"sv"_q, u"瑞典语"_q }, { u"sw"_q, u"斯瓦希里语"_q }, { u"tl"_q, u"菲律宾语"_q },
		{ u"ur"_q, u"乌尔都语"_q }, { u"zt"_q, u"繁体中文"_q }
	};
	return Lang::GetInstance().id().startsWith(u"zh"_q) ? chinese.value(code, fallback) : fallback;
}

QString ModelFlag(const QString &code) {
	static const auto countries = [] {
		auto result = QMap<QString, QString>();
		for (const auto &pair : u"af:ZA,ar:SA,be:BY,bg:BG,bn:BD,ca:ES,cs:CZ,cy:GB,da:DK,de:DE,el:GR,en:GB,es:ES,et:EE,fa:IR,fi:FI,fr:FR,ga:IE,gl:ES,gu:IN,he:IL,hi:IN,hr:HR,ht:HT,hu:HU,id:ID,is:IS,it:IT,ja:JP,ka:GE,kn:IN,ko:KR,lt:LT,lv:LV,mk:MK,mr:IN,ms:MY,mt:MT,nl:NL,no:NO,pl:PL,pt:PT,ro:RO,ru:RU,sk:SK,sl:SI,sq:AL,sv:SE,sw:TZ,ta:IN,te:IN,th:TH,tl:PH,tr:TR,uk:UA,ur:PK,vi:VN,zh:CN"_q.split(',')) {
			const auto fields = pair.split(':');
			result.insert(fields[0], fields[1]);
		}
		result.insert(u"az"_q, u"AZ"_q);
		result.insert(u"ky"_q, u"KG"_q);
		result.insert(u"nb"_q, u"NO"_q);
		result.insert(u"pb"_q, u"BR"_q);
		result.insert(u"zt"_q, u"TW"_q);
		return result;
	}();
	const auto country = countries.value(code);
	if (country.size() != 2) return u"🌐"_q;
	const char32_t points[] = { char32_t(0x1F1E6 + country[0].unicode() - 'A'), char32_t(0x1F1E6 + country[1].unicode() - 'A') };
	return QString::fromUcs4(points, 2);
}

QString ModelStatus(const TranslationModel &model) {
	switch (model.state) {
	case ModelState::Queued: return Text(u"排队中", u"Queued");
	case ModelState::Downloading:
		return model.total > 0 ? QString::number(std::min(qint64(100), model.received * 100 / model.total))
			+ u"% · "_q + Size(model.received) + u" / "_q + Size(model.total)
			: (model.received ? Size(model.received) : Text(u"正在连接…", u"Connecting…"));
	case ModelState::Installing: return Text(u"正在校验并安装…", u"Verifying and installing…");
	case ModelState::Removing: return Text(u"正在删除…", u"Removing…");
	case ModelState::Installed: return Text(u"已安装", u"Installed") + (model.bytes ? u" · "_q + Size(model.bytes) : QString());
	case ModelState::Failed: return model.error;
	case ModelState::Interrupted: return Text(u"下载已中断，可重新下载", u"Interrupted. Download again");
	case ModelState::Available: return {};
	}
	Unexpected("Translation model state");
}

} // namespace Rovegram
