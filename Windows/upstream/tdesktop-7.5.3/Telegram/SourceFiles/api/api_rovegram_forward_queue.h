#pragma once
#include "data/data_histories.h"
#include <rpl/variable.h>
#include <QtCore/QObject>
#include <QtCore/QTimer>
#include <deque>

namespace Rovegram {
class ForwardQueue final : public QObject {
public:
	explicit ForwardQueue(not_null<Main::Session*> session);
	~ForwardQueue();
	void enqueue(not_null<History*> history, FullReplyTo replyTo, uint64 randomId,
		Fn<Data::Histories::PreparedMessage(not_null<History*>, FullReplyTo)> build,
		Fn<void(const MTPUpdates&, const MTP::Response&)> done,
		Fn<void(const MTP::Error&, const MTP::Response&)> fail);
	void cancel();
	[[nodiscard]] rpl::producer<QString> status() const;
	[[nodiscard]] rpl::producer<bool> activeValue() const;
private:
	struct Batch {
		not_null<History*> history;
		FullReplyTo replyTo;
		uint64 randomId;
		Fn<Data::Histories::PreparedMessage(not_null<History*>, FullReplyTo)> build;
		Fn<void(const MTPUpdates&, const MTP::Response&)> done;
		Fn<void(const MTP::Error&, const MTP::Response&)> fail;
	};
	void next();
	void updateStatus();
	const not_null<Main::Session*> _session;
	std::deque<Batch> _queue;
	QTimer _timer;
	rpl::lifetime _lifetime;
	rpl::variable<QString> _status;
	rpl::variable<bool> _active = false;
	int _request = 0;
	int _completed = 0;
	int _total = 0;
	int _attempt = 0;
	uint64 _generation = 0;
};
} // namespace Rovegram
