#include "settings/rovegram_translation.h"

#include "core/rovegram_settings.h"
#include "lang/lang_keys.h"
#include "lang/translate_rovegram_models.h"
#include "settings/rovegram_settings.h"
#include "settings/settings_builder.h"
#include "settings/settings_common_session.h"
#include "ui/boxes/confirm_box.h"
#include "ui/widgets/buttons.h"
#include "ui/widgets/checkbox.h"
#include "ui/widgets/fields/input_field.h"
#include "ui/search_field_controller.h"
#include "ui/widgets/labels.h"
#include "ui/wrap/slide_wrap.h"
#include "ui/wrap/vertical_layout.h"
#include "ui/vertical_list.h"
#include "window/window_session_controller.h"
#include "styles/style_settings.h"
#include "styles/style_layers.h"
#include "styles/style_menu_icons.h"
#include <QtCore/QCollator>
#include <QtCore/QTimer>

namespace Rovegram {
namespace {

class ModelRow final : public Ui::RpWidget {
public:
	ModelRow(QWidget *parent, not_null<Window::SessionController*> controller,
			const TranslationModel &model)
	: RpWidget(parent)
	, _controller(controller)
	, _code(model.code)
	, _flag(Ui::CreateChild<Ui::FlatLabel>(this, ModelFlag(model.to), st::boxLabel))
	, _name(Ui::CreateChild<Ui::FlatLabel>(this,
		ModelLanguageName(model.to, model.targetName), st::boxLabel))
	, _details(Ui::CreateChild<Ui::FlatLabel>(this, st::settingsUpdateState))
	, _action(Ui::CreateChild<Ui::IconButton>(this, st::roveModelAction)) {
		_flag->setAttribute(Qt::WA_TransparentForMouseEvents);
		_name->setAttribute(Qt::WA_TransparentForMouseEvents);
		_details->setAttribute(Qt::WA_TransparentForMouseEvents);
		setProperty("rove-model-code", _code);
		_action->setFocusPolicy(Qt::StrongFocus);
		_action->addClickHandler([=] { activate(); });
		refresh();
	}

	const QString &code() const { return _code; }
	bool interacting() const { return _action->underMouse() || _action->hasFocus(); }
	void refresh() {
		const auto model = ModelManager::Instance().find(_code);
		if (!model) return;
		const auto direction = ModelLanguageName(model->from, model->sourceName)
			+ u" → "_q + ModelLanguageName(model->to, model->targetName);
		const auto status = ModelStatus(*model);
		const auto details = direction + (status.isEmpty() ? QString() : u"\n"_q + status);
		if (details != _lastDetails) {
			_lastDetails = details;
			_details->setText(details);
			resizeToWidth(width());
		}
		const auto running = model->state == ModelState::Queued || model->state == ModelState::Downloading;
		const auto locked = model->state == ModelState::Installing || model->state == ModelState::Removing;
		_action->setDisabled(locked);
		const auto icon = running ? &st::menuIconCancel
			: model->installed ? &st::menuIconDelete
			: model->state == ModelState::Failed ? &st::menuIconRestore : &st::menuIconDownload;
		// IconButton otherwise falls back to the style's download hover icon.
		_action->setIconOverride(icon, icon);
		const auto action = running ? Text(u"取消下载", u"Cancel download")
			: model->installed ? Text(u"删除模型", u"Delete model")
			: Text(u"下载模型", u"Download model");
		_action->setAccessibleName(action + u" · "_q + direction);
		_action->setToolTip(action + u" · "_q + direction);
	}

protected:
	int resizeGetHeight(int width) override {
		const auto left = st::settingsButton.padding.left();
		const auto top = st::settingsButton.padding.top();
		const auto available = std::max(1, width - left - _action->width() - st::settingsButton.padding.right());
		_name->resizeToWidth(available);
		_details->resizeToWidth(available);
		_flag->resizeToWidth(left - st::settingsButton.iconLeft);
		_flag->moveToLeft(st::settingsButton.iconLeft, top);
		_name->moveToLeft(left, top);
		_details->moveToLeft(left, top + _name->height());
		const auto height = std::max(_action->height() + top * 2,
			top * 2 + _name->height() + _details->height());
		_action->moveToRight(st::settingsButton.padding.right(), (height - _action->height()) / 2, width);
		return height;
	}

private:
	void activate() {
		const auto model = ModelManager::Instance().find(_code);
		if (!model) return;
		if (model->state == ModelState::Queued || model->state == ModelState::Downloading) {
			ModelManager::Instance().cancel(_code);
		} else if (model->installed) {
			_controller->show(Ui::MakeConfirmBox({
				.text = ModelLanguageName(model->from, model->sourceName) + u" → "_q
					+ ModelLanguageName(model->to, model->targetName)
					+ Text(u"\n\n删除此离线模型？经过这个方向的中转翻译也会暂时不可用，需要时可重新下载。",
						u"\n\nDelete this offline model? Translation routes using this direction will also be unavailable until it is downloaded again."),
				.confirmed = [code = _code](Fn<void()> close) { close(); ModelManager::Instance().remove(code); },
				.confirmText = Text(u"删除", u"Delete"),
			}));
		} else {
			ModelManager::Instance().install(_code);
		}
	}

	const not_null<Window::SessionController*> _controller;
	const QString _code;
	const not_null<Ui::FlatLabel*> _flag;
	const not_null<Ui::FlatLabel*> _name;
	const not_null<Ui::FlatLabel*> _details;
	const not_null<Ui::IconButton*> _action;
	QString _lastDetails;

};

class ModelsSection final : public Settings::Section<ModelsSection> {
public:
	ModelsSection(QWidget *parent, not_null<Window::SessionController*> controller);
	rpl::producer<QString> title() override {
		return rpl::single(Text(u"本机翻译模型", u"Local translation models"));
	}
	void sectionSaveState(std::any &state) override {
		state = _search.field->getLastText();
	}
	void sectionRestoreState(const std::any &state) override {
		if (const auto value = std::any_cast<QString>(&state)) {
			_search.field->setText(*value);
			refresh();
		}
	}

private:
	void refresh();
	Settings::SectionSearchRow _search;
	Ui::VerticalLayout *_content = nullptr;
	Ui::VerticalLayout *_list = nullptr;
	Ui::FlatLabel *_empty = nullptr;
	std::vector<Ui::SlideWrap<ModelRow>*> _rows;
	QTimer _reorder;

};

const auto Meta = Settings::Builder::BuildHelper({
	.id = ModelsSection::Id(),
	.parentId = SettingsId(),
	.title = &tr::lng_rove_models,
	.icon = &st::menuIconDownload,
}, [](Settings::Builder::SectionBuilder &builder) {
	builder.addSubsectionTitle({ .id = u"rovegram/model-list"_q,
		.title = rpl::single(Text(u"本机翻译模型", u"Local translation models")),
		.keywords = { u"offline"_q, u"models"_q, u"模型"_q, u"国旗"_q } });
});

ModelsSection::ModelsSection(QWidget *parent, not_null<Window::SessionController*> controller)
: Section(parent, controller)
, _search(Settings::CreateSectionSearchRow(this)) {
	_content = Ui::CreateChild<Ui::VerticalLayout>(this);
	Ui::AddSkip(_content);
	Ui::AddSubsectionTitle(_content, ModelManager::Instance().changes() | rpl::map([] {
		return ModelManager::Instance().summary();
	}));
	Ui::AddDividerText(_content, rpl::single(Text(
		u"Argos 模型按需下载，离开此页仍继续。",
		u"Argos models download as needed, even after you leave.")));
	_content->add(object_ptr<Ui::RpWidget>::fromRaw(_search.row));
	_list = _content->add(object_ptr<Ui::VerticalLayout>(_content));
	for (const auto &model : ModelManager::Instance().models()) {
		const auto row = _list->add(object_ptr<Ui::SlideWrap<ModelRow>>(_list,
			object_ptr<ModelRow>(_list, controller, model)));
		row->setDuration(0);
		_rows.push_back(row);
	}
	_empty = _content->add(object_ptr<Ui::FlatLabel>(_content,
		Text(u"没有符合条件的模型", u"No matching models"), st::boxLabel), st::settingsCheckboxPadding);
	_search.field->changes() | rpl::on_next([=] { refresh(); }, lifetime());
	_reorder.setSingleShot(true);
	QObject::connect(&_reorder, &QTimer::timeout, this, [=] { refresh(); });
	ModelManager::Instance().changes() | rpl::on_next([=] { refresh(); }, lifetime());
	Ui::ResizeFitChild(this, _content);
}

void ModelsSection::refresh() {
	const auto query = _search.field->getLastText().trimmed();
	auto visible = 0;
	for (const auto row : _rows) {
		const auto model = ModelManager::Instance().find(row->entity()->code());
		if (!model) continue;
		row->entity()->refresh();
		const auto haystack = ModelLanguageName(model->from, model->sourceName) + ' '
			+ ModelLanguageName(model->to, model->targetName) + ' '
			+ model->sourceName + ' ' + model->targetName + ' ' + model->code;
		const auto shown = query.isEmpty() || haystack.contains(query, Qt::CaseInsensitive);
		row->toggle(shown, anim::type::instant);
		visible += shown;
	}
	_empty->setVisible(!visible);
	if (ranges::any_of(_rows, [](const auto row) { return row->entity()->interacting(); })) {
		_reorder.start(500);
		return;
	}
	auto order = _rows;
	const auto collator = QCollator();
	ranges::stable_sort(order, [&](const auto a, const auto b) {
		const auto left = ModelManager::Instance().find(a->entity()->code());
		const auto right = ModelManager::Instance().find(b->entity()->code());
		if (left->installed != right->installed) return left->installed;
		const auto name = collator.compare(ModelLanguageName(left->to, left->targetName), ModelLanguageName(right->to, right->targetName));
		return name ? (name < 0) : (left->code < right->code);
	});
	for (auto index = 0; index != order.size(); ++index) {
		const auto old = int(ranges::find(_rows, order[index]) - begin(_rows));
		if (old == index) continue;
		_list->reorderRows(old, index);
		const auto row = _rows[old];
		_rows.erase(begin(_rows) + old);
		_rows.insert(begin(_rows) + index, row);
	}
}

} // namespace

Settings::Type ModelsId() { return ModelsSection::Id(); }

} // namespace Rovegram
