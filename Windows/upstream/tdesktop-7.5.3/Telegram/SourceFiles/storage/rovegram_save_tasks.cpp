#include "storage/rovegram_save_tasks.h"
#include "core/rovegram_settings.h"
#include "core/file_utilities.h"
#include "data/data_document.h"
#include "data/data_file_origin.h"
#include "data/data_document_media.h"
#include "data/data_media_types.h"
#include "data/data_photo.h"
#include "data/data_photo_media.h"
#include "data/data_session.h"
#include "history/history_item.h"
#include "main/main_account.h"
#include "main/main_session.h"
#include "storage/storage_account.h"
#include <QtCore/QDir>
#include <QtCore/QFileInfo>
#include <QtCore/QRegularExpression>
#include <QtCore/QUuid>

namespace Rovegram {
SaveTasks::SaveTasks(not_null<Main::Session*> session, MessageIdsList ids, QString directory, int concurrency)
: _session(session), _ids(std::move(ids)), _directory(QDir(directory).absolutePath()), _concurrency(std::clamp(concurrency, 1, 9)) {
	_timer.setInterval(250);
	QObject::connect(&_timer, &QTimer::timeout, this, [=] { tick(); });
	session->account().sessionChanges() | rpl::on_next([=](Main::Session *current) {
		if (current != _session) { cancel(); _session = nullptr; }
	}, _lifetime);
}
SaveTasks::~SaveTasks() { cancel(); }
rpl::producer<QString> SaveTasks::status() const { return _status.value(); }
void SaveTasks::start() { if (_session) { _timer.start(); tick(); } }
void SaveTasks::stop(Active &task) {
	if (task.document && task.document->loadingFilePath() == task.temporary) task.document->cancel();
	if (task.photo && task.photo->owner()->loading()) task.photo->owner()->cancel();
	if (QFileInfo(task.temporary).absolutePath() == _directory
		&& QFileInfo(task.temporary).fileName().startsWith(u".rove-save-"_q)) QFile::remove(task.temporary);
}
void SaveTasks::cancel() {
	_timer.stop();
	for (auto &task : _active) stop(task);
	_active.clear();
	_status = Text(u"已停止。已保存：", u"Stopped. Saved: ") + QString::number(_saved)
		+ Text(u"，跳过或失败：", u", skipped or failed: ") + QString::number(_failed);
}
bool SaveTasks::begin(FullMsgId id) {
	const auto item = _session->data().message(id);
	if (!item || !item->allowsForward() || item->isEphemeral() || !item->media()) return false;
	const auto document = item->media()->document();
	const auto photo = item->media()->photo();
	if ((!document && !photo) || (document && (document->forbidsFileSave() || document->loading())) || (photo && photo->loading())) return false;
	auto name = document ? document->filename() : u"photo.jpg"_q;
	name.replace(QRegularExpression(u"[<>:\"/\\\\|?*\\x00-\\x1f]"_q), u"_"_q);
	while (name.endsWith('.') || name.endsWith(' ')) name.chop(1);
	if (name.isEmpty()) name = u"file"_q;
	name = QString::number(id.msg.bare) + '-' + name.right(160);
	const auto destination = filedialogNextFilename(name, QString(), _directory);
	const auto temporary = _directory + u"/.rove-save-"_q + QUuid::createUuid().toString(QUuid::WithoutBraces) + u".part"_q;
	// A unique staging file prevents the native save path from replacing user files.
	if (QFileInfo(destination).absolutePath() != _directory) return false;
	auto task = Active{ .id = id, .document = document, .temporary = temporary, .destination = destination };
	if (document) {
		document->save(id, temporary);
	} else {
		task.photo = photo->createMediaView();
		task.photo->wanted(Data::PhotoSize::Large, id);
	}
	_active.push_back(std::move(task));
	return true;
}
void SaveTasks::tick() {
	if (!_session) return;
	for (auto i = _active.begin(); i != _active.end();) {
		const auto item = _session->data().message(i->id);
		auto finished = false;
		auto success = false;
		if (!item || !item->allowsForward() || item->isEphemeral()) {
			finished = true;
		} else if (i->document) {
			const auto file = QFileInfo(i->temporary);
			if (i->document->forbidsFileSave()) {
				finished = true;
			} else if (!i->document->loading()) {
				finished = true;
				success = file.exists() && file.size() == i->document->size;
			}
		} else if (i->photo->loaded()) {
			finished = true;
			success = i->photo->saveToFile(i->temporary);
		} else if (i->photo->owner()->failed(Data::PhotoSize::Large) || !i->photo->owner()->loading()) {
			finished = true;
		}
		if (!finished) { ++i; continue; }
		if (success) {
			// Re-check collisions after download. QFile::rename never overwrites.
			i->destination = filedialogNextFilename(QFileInfo(i->destination).fileName(), QString(), _directory);
			success = QFile::rename(i->temporary, i->destination);
			if (success && i->document) {
				const auto location = Core::FileLocation(i->destination);
				i->document->setLocation(location);
				_session->local().writeFileLocation(i->document->mediaKey(), location);
			}
		}
		if (success) ++_saved;
		else { ++_failed; stop(*i); }
		i = _active.erase(i);
	}
	while (_active.size() < _concurrency && _next < _ids.size()) {
		if (!begin(_ids[_next++])) ++_failed;
	}
	auto percent = 0.;
	for (const auto &task : _active) percent += task.document ? task.document->progress() : task.photo->progress();
	_status = Text(u"已保存：", u"Saved: ") + QString::number(_saved) + u" / "_q + QString::number(_ids.size())
		+ Text(u"\n跳过或失败：", u"\nSkipped or failed: ") + QString::number(_failed)
		+ Text(u"\n正在下载：", u"\nDownloading: ") + QString::number(_active.size())
		+ (_active.empty() ? QString() : u" · "_q + QString::number(int(100 * percent / _active.size())) + '%')
		+ '\n' + _directory;
	if (_next == _ids.size() && _active.empty()) _timer.stop();
}
} // namespace Rovegram
