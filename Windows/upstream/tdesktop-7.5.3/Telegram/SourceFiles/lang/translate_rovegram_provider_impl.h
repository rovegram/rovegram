#pragma once

namespace Rovegram::TranslationDetails {

using Request = Ui::TranslateProviderRequest;
using Result = Ui::TranslateProviderResult;
using Error = Ui::TranslateProviderError;

class Provider final : public QObject, public Ui::TranslateProvider {
public:
	Provider(not_null<Main::Session*> session, bool fullChat, bool installedOnly = false)
	: _session(session)
	, _fullChat(fullChat)
	, _installedOnly(installedOnly)
	, _mode(TranslationMode(session)) {
		_timeout.setSingleShot(true);
		_modelTimeout.setSingleShot(true);
		_idle.setSingleShot(true);
		ConfigureTranslationProcess(_process);
		QObject::connect(&_process, &QProcess::readyReadStandardOutput, this, [=] { read(); });
		QObject::connect(&_process, &QProcess::readyReadStandardError, this, [=] { _process.readAllStandardError(); });
		QObject::connect(&_process, &QProcess::errorOccurred, this, [=] {
			if (_process.error() == QProcess::FailedToStart) {
				const auto serial = _serial;
				QTimer::singleShot(0, this, [=] { if (serial == _serial) fail(); });
			}
		});
		QObject::connect(&_process, qOverload<int, QProcess::ExitStatus>(&QProcess::finished), this, [=] {
			if (_idleStopping) { _idleStopping = false; next(); }
			else if (!_jobs.empty()) fail();
		});
		QObject::connect(&_timeout, &QTimer::timeout, this, [=] { _process.kill(); });
		QObject::connect(&_modelTimeout, &QTimer::timeout, this, [=] { fail(true); });
		QObject::connect(&_idle, &QTimer::timeout, this, [=] {
			if (_jobs.empty() && _process.state() != QProcess::NotRunning) {
				_idleStopping = true;
				_process.kill();
			}
		});
		Changes() | rpl::on_next([=] {
			const auto mode = TranslationMode(_session);
			if (mode == _mode) return;
			_mode = mode;
			const auto weak = QPointer<Provider>(this);
			resetLocal();
			if (!weak) return;
			const auto batches = _batches;
			for (const auto &[id, batch] : batches) {
				batch->cloud.reset();
				for (auto i = 0; i != batch->requests.size(); ++i) {
					deliver(id, i, { .error = Error::Unknown });
					if (!weak) return;
				}
			}
		}, _lifetime);
		ModelManager::Instance().invalidations() | rpl::on_next([=] { resetLocal(); }, _lifetime);
		ModelManager::Instance().changes() | rpl::on_next([=] { modelsChanged(); }, _lifetime);
	}
	~Provider() {
		CancelTranslationRuntime(this);
		_lifetime.destroy();
		_process.disconnect(this);
		_process.kill();
		_process.waitForFinished(1000);
	}
	bool supportsMessageId() const override { return false; }
	void request(Request request, LanguageId to, Fn<void(Result)> done) override {
		requestBatch({ std::move(request) }, to,
			[done = std::move(done)](int, Result result) { done(std::move(result)); }, [] {});
	}
	void requestBatch(std::vector<Request> requests, const LanguageId &to,
			Fn<void(int, Result)> doneOne, Fn<void()> doneAll) override {
		if (requests.empty()) { doneAll(); return; }
		if (requests.size() > 256 || _batches.size() >= 16) {
			for (auto i = 0; i != requests.size(); ++i) doneOne(i, { .error = Error::Unknown });
			doneAll();
			return;
		}
		const auto id = ++_batchSerial;
		const auto batch = std::make_shared<Batch>();
		batch->requests = std::move(requests);
		batch->to = to;
		batch->pending.assign(batch->requests.size(), true);
		batch->started.assign(batch->requests.size(), false);
		batch->remaining = int(batch->requests.size());
		batch->doneOne = std::move(doneOne);
		batch->doneAll = std::move(doneAll);
		batch->mode = _mode;
		_batches.emplace(id, batch);
		const auto weak = QPointer<Provider>(this);
		if (_installedOnly || _mode == 1 || (_mode == 0 && _fullChat && !_session->premium())) {
			for (auto i = 0; i != batch->requests.size(); ++i) {
				local(id, i);
				if (!weak) return;
			}
			return;
		}
		batch->cloud = Ui::CreateMTProtoTranslateProvider(_session);
		batch->cloud->requestBatch(batch->requests, to, [weak, id](int index, Result result) {
			if (weak) weak->cloudResult(id, index, std::move(result));
		}, [] {});
		if (!weak) return;
		QTimer::singleShot(20000, this, [=] {
			const auto found = _batches.find(id);
			if (found == end(_batches)) return;
			const auto current = found->second;
			current->cloud.reset();
			for (auto i = 0; i != current->requests.size(); ++i) {
				cloudResult(id, i, { .error = Error::Unknown });
				if (!weak) return;
			}
		});
	}

private:
	struct Batch {
		std::vector<Request> requests;
		LanguageId to;
		std::vector<bool> pending;
		std::vector<bool> started;
		Fn<void(int, Result)> doneOne;
		Fn<void()> doneAll;
		std::unique_ptr<Ui::TranslateProvider> cloud;
		int remaining = 0;
		int mode = 0;
	};
	struct Job { Request request; LanguageId to; Fn<void(Result)> done; bool requestedModels = false; };
	void cloudResult(int id, int index, Result result) {
		const auto found = _batches.find(id);
		if (found == end(_batches)) return;
		const auto batch = found->second;
		if (index < 0 || index >= batch->requests.size() || !batch->pending[index] || batch->started[index]) return;
		if (!result.text && batch->mode == 0 && _mode == 0
			&& (result.error == Error::CloudUnsupported || result.error == Error::PermissionDenied)) local(id, index);
		else deliver(id, index, std::move(result));
	}
	void local(int id, int index) {
		const auto batch = _batches.at(id);
		batch->started[index] = true;
		if (_jobs.size() >= 256 || batch->requests[index].text.text.size() > 32768) {
			deliver(id, index, { .error = Error::Unknown });
			return;
		}
		_jobs.push_back({ batch->requests[index], batch->to,
			[weak = QPointer<Provider>(this), id, index](Result result) {
				if (weak) weak->deliver(id, index, std::move(result));
			} });
		if (_jobs.size() == 1) next();
	}
	void deliver(int id, int index, Result result) {
		const auto found = _batches.find(id);
		if (found == end(_batches)) return;
		const auto batch = found->second;
		if (!batch->pending[index]) return;
		batch->pending[index] = false;
		const auto finished = !--batch->remaining;
		const auto weak = QPointer<Provider>(this);
		batch->doneOne(index, std::move(result));
		if (!weak) return;
		if (finished) {
			QTimer::singleShot(0, this, [=] { _batches.erase(id); });
			batch->doneAll();
		}
	}
	void resetLocal() {
		CancelTranslationRuntime(this);
		++_runtimeGeneration;
		_waitingRuntime = false;
		_timeout.stop();
		_modelTimeout.stop();
		_waitingModels.clear();
		_idle.stop();
		++_serial;
		_process.blockSignals(true);
		_process.kill();
		_process.waitForFinished(1000);
		_process.readAllStandardOutput();
		_process.blockSignals(false);
		_idleStopping = false;
		_buffer.clear();
		const auto jobs = std::exchange(_jobs, {});
		const auto weak = QPointer<Provider>(this);
		for (const auto &job : jobs) {
			job.done({ .error = Error::Unknown });
			if (!weak) return;
		}
	}
	void next() {
		if (_jobs.empty()) { _idle.start(30000); return; }
		if (_waitingRuntime) return;
		if (!TranslationRuntimeReady()) {
			if (_installedOnly) {
				// Passive news translation must never install a runtime.
				fail(true);
				return;
			}
			_waitingRuntime = true;
			const auto generation = ++_runtimeGeneration;
			EnsureTranslationRuntime(this, [=](bool ready) {
				if (generation != _runtimeGeneration) return;
				_waitingRuntime = false;
				if (ready) next(); else fail();
			});
			return;
		}
		if (!_waitingModels.isEmpty()) return;
		_idle.stop();
		if (_idleStopping) return;
		_buffer.clear();
		const auto &job = _jobs.front();
		const auto input = QJsonObject{
			{ u"id"_q, ++_serial }, { u"text"_q, job.request.text.text }, { u"to"_q, job.to.twoLetterCode() },
		};
		if (_process.state() == QProcess::NotRunning) _process.start();
		_process.write(QJsonDocument(input).toJson(QJsonDocument::Compact) + '\n');
		_timeout.start(120000);
	}
	void read() {
		_buffer += _process.readAllStandardOutput();
		if (_buffer.size() > 1024 * 1024) { _process.kill(); return; }
		const auto weak = QPointer<Provider>(this);
		while (_buffer.contains('\n')) {
			const auto newline = _buffer.indexOf('\n');
			const auto line = _buffer.left(newline);
			_buffer.remove(0, newline + 1);
			const auto result = QJsonDocument::fromJson(line).object();
			if (_jobs.empty() || result.value(u"id"_q).toInt() != _serial) continue;
			if (result.contains(u"text"_q)) complete({ .text = TextWithEntities{ .text = result.value(u"text"_q).toString() } });
			else if (result.value(u"error"_q).toString() == u"model-missing"_q
				&& !_jobs.front().requestedModels) {
				prepareModels(result.value(u"models"_q).toArray(), result.value(u"downloadEligible"_q).toBool());
			} else fail(result.value(u"error"_q).toString() == u"model-missing"_q);
			if (!weak) return;
		}
	}
	void prepareModels(const QJsonArray &models, bool eligible) {
		if (_installedOnly) {
			fail(true);
			return;
		}
		if (models.isEmpty() || models.size() > 2) { fail(true); return; }
		auto codes = QStringList();
		for (const auto &model : models) {
			const auto code = model.toString();
			if (code.isEmpty() || codes.contains(code)) { fail(true); return; }
			codes.push_back(code);
		}
		const auto context = ModelManager::contextKey(_session->uniqueId(), _jobs.front().request.peerId);
		(void)ModelManager::Instance().requestModels(context, codes, eligible);
		complete({ .error = Error::LocalLanguagePackMissing });
	}
	void modelsChanged() {
		// Download progress must never hold the inference queue.
	}
	void fail(bool missing = false) {
		if (_jobs.empty()) return;
		// Once automatic preparation was attempted, use the native retryable
		// error, not an instruction to manually install packs in system settings.
		const auto manual = missing && !_jobs.front().requestedModels;
		complete({ .error = manual ? Error::LocalLanguagePackMissing : Error::Unknown });
	}
	void complete(Result result) {
		_timeout.stop();
		_modelTimeout.stop();
		_waitingModels.clear();
		auto done = std::move(_jobs.front().done);
		_jobs.pop_front();
		next();
		done(std::move(result));
	}
	const not_null<Main::Session*> _session;
	const bool _fullChat;
	const bool _installedOnly;
	int _mode = 0;
	std::map<int, std::shared_ptr<Batch>> _batches;
	int _batchSerial = 0;
	QProcess _process;
	QTimer _timeout;
	QTimer _modelTimeout;
	QTimer _idle;
	QByteArray _buffer;
	std::deque<Job> _jobs;
	rpl::lifetime _lifetime;
	int _serial = 0;
	bool _idleStopping = false;
	bool _preparingModels = false;
	bool _waitingRuntime = false;
	int _runtimeGeneration = 0;
	QStringList _waitingModels;

};

} // namespace Rovegram::TranslationDetails
