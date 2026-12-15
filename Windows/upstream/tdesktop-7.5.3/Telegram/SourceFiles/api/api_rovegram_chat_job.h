#pragma once

#include "mtproto/sender.h"
#include <rpl/variable.h>
#include <QtCore/QObject>
#include <QtCore/QSaveFile>
#include <QtCore/QTimer>

class PeerData;
namespace Rovegram {
[[nodiscard]] bool CanExportChatText(not_null<PeerData*> peer);
struct ChatFilter {
	int from = 0;
	int till = 0;
	int types = 15; // text, media, polls, other
	QString contains;
};

// One job is owned by its dialog and account. Closing it cancels pending work.
class ChatJob final : public QObject {
public:
	ChatJob(not_null<PeerData*> peer, ChatFilter filter, QString path = {});
	~ChatJob();
	void start();
	void cancel();
	void deletePreviewed();
	[[nodiscard]] rpl::producer<QString> status() const;
	[[nodiscard]] bool canDeletePreview() const;
	[[nodiscard]] int previewCount() const;
	[[nodiscard]] QString previewText() const;
private:
	void fetch();
	void page(const MTPmessages_Messages &result);
	void finishScan();
	void deleteNext();
	void failed(const MTP::Error &error, Fn<void()> retry);
	void error(QString message);
	const not_null<PeerData*> _peer;
	const ChatFilter _filter;
	const QString _path;
	std::unique_ptr<MTP::Sender> _api;
	rpl::lifetime _lifetime;
	mtpRequestId _request = 0;
	QTimer _timer;
	std::unique_ptr<QSaveFile> _output;
	rpl::variable<QString> _status;
	QVector<MTPint> _ids;
	QStringList _examples;
	int _offset = 0;
	int _scanned = 0;
	int _matched = 0;
	int _deleted = 0;
	int _attempt = 0;
	bool _active = false;
	bool _ready = false;
	bool _html = false;
};
} // namespace Rovegram
