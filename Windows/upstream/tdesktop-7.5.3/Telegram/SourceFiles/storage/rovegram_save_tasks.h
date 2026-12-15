#pragma once
#include "data/data_msg_id.h"
#include <rpl/variable.h>
#include <QtCore/QObject>
#include <QtCore/QTimer>

class DocumentData;
namespace Data { class PhotoMedia; }
namespace Main { class Session; }
namespace Rovegram {
class SaveTasks final : public QObject {
public:
	SaveTasks(not_null<Main::Session*> session, MessageIdsList ids, QString directory, int concurrency);
	~SaveTasks();
	void start();
	void cancel();
	[[nodiscard]] rpl::producer<QString> status() const;
private:
	struct Active {
		FullMsgId id;
		DocumentData *document = nullptr;
		std::shared_ptr<Data::PhotoMedia> photo;
		QString temporary;
		QString destination;
	};
	void tick();
	void stop(Active &task);
	bool begin(FullMsgId id);
	Main::Session *_session;
	const MessageIdsList _ids;
	const QString _directory;
	const int _concurrency;
	std::vector<Active> _active;
	QTimer _timer;
	rpl::variable<QString> _status;
	rpl::lifetime _lifetime;
	int _next = 0;
	int _saved = 0;
	int _failed = 0;
};
} // namespace Rovegram
