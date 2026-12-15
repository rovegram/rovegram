#pragma once

#include <rpl/event_stream.h>
#include <QtCore/QObject>
#include <QtCore/QProcess>
#include <QtCore/QElapsedTimer>
#include <QtCore/QMap>
#include <deque>

namespace Rovegram {

enum class ModelState { Available, Queued, Downloading, Installing, Installed, Removing, Failed, Interrupted };

struct TranslationModel {
	QString code;
	QString from;
	QString to;
	QString sourceName;
	QString targetName;
	ModelState state = ModelState::Available;
	bool installed = false;
	qint64 bytes = 0;
	qint64 received = 0;
	qint64 total = 0;
	QString error;
};

class ModelManager final : public QObject {
public:
	static ModelManager &Instance();
	explicit ModelManager(QObject *parent);
	~ModelManager();
	[[nodiscard]] const std::vector<TranslationModel> &models() const;
	[[nodiscard]] const TranslationModel *find(const QString &code) const;
	[[nodiscard]] rpl::producer<> changes() const;
	[[nodiscard]] rpl::producer<> invalidations() const;
	[[nodiscard]] QString summary() const;
	[[nodiscard]] bool busy() const;
	void install(const QString &code);
	[[nodiscard]] bool ensureModels(const QStringList &codes);
	[[nodiscard]] bool requestModels(const QString &context, const QStringList &codes, bool eligible);
	[[nodiscard]] QStringList pendingModels(const QString &context) const;
	[[nodiscard]] std::vector<QStringList> pendingRoutes(const QString &context) const;
	[[nodiscard]] bool claimPrompt(const QString &context);
	void dismissPrompt(const QString &context);
	void approveModels(const QString &context, const QStringList &codes);
	[[nodiscard]] static QString contextKey(uint64 account, uint64 peer);
	void remove(const QString &code);
	void cancel(const QString &code);
	void refresh();

private:
	struct Job { QString command; QString code; };
	void enqueue(Job job);
	void next();
	void read();
	void finished(int code);
	void persist();
	TranslationModel *mutableModel(const QString &code);
	QProcess _process;
	QByteArray _buffer;
	std::vector<TranslationModel> _models;
	std::deque<Job> _jobs;
	QElapsedTimer _clock;
	QMap<QString, qint64> _retryAfter;
	QMap<QString, std::vector<QStringList>> _pendingRoutes;
	bool _admitting = false;
	rpl::event_stream<> _changes;
	rpl::event_stream<> _invalidations;
	bool _cancelled = false;
	bool _reported = false;
	bool _stopping = false;
	bool _running = false;
	int _serial = 0;

};

[[nodiscard]] QString ModelLanguageName(const QString &code, const QString &fallback);
[[nodiscard]] QString ModelFlag(const QString &code);
[[nodiscard]] QString ModelStatus(const TranslationModel &model);

} // namespace Rovegram
