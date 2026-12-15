#pragma once

#include <algorithm>
#include <array>

#include <QtGui/QImage>
#include <QtGui/QPainter>
#include <QtGui/QPainterPath>
#include <QtGui/QLinearGradient>
#include <QtGui/QRadialGradient>

namespace Rovegram {

inline QImage RoundedAppIcon(const QImage &source, int size) {
	QImage result(size, size, QImage::Format_ARGB32_Premultiplied);
	result.fill(Qt::transparent);
	QPainter painter(&result);
	painter.setRenderHint(QPainter::Antialiasing);
	painter.setRenderHint(QPainter::SmoothPixmapTransform);
	const auto inset = size * .035;
	const auto bounds = QRectF(inset, inset, size - 2 * inset, size - 2 * inset);
	QPainterPath path;
	path.addRoundedRect(bounds, size * .235, size * .235);
	painter.setClipPath(path);
	painter.drawImage(bounds, source);
	return result;
}

inline const QImage &AppIcon(int variant = 0) {
	static const auto icons = std::array<QImage, 4>{
		RoundedAppIcon(QImage(QStringLiteral(":/gui/art/rovegram/main.png")), 512),
		RoundedAppIcon(QImage(QStringLiteral(":/gui/art/rovegram/blue.png")), 512),
		RoundedAppIcon(QImage(QStringLiteral(":/gui/art/rovegram/gold.png")), 512),
		RoundedAppIcon(QImage(QStringLiteral(":/gui/art/rovegram/night.png")), 512),
	};
	return icons[std::clamp(variant, 0, 3)];
}

inline QImage UnreadDot(QImage image, bool muted) {
	QPainter painter(&image);
	painter.setRenderHint(QPainter::Antialiasing);
	const auto side = image.width();
	const auto radius = std::max(2., side * .105);
	painter.setPen(QPen(Qt::white, std::max(1., side * .045)));
	painter.setBrush(muted ? QColor(126, 145, 164) : QColor(40, 172, 243));
	painter.drawEllipse(QPointF(side - radius - 1, radius + 1), radius, radius);
	return image;
}

inline void PaintWelcome(QPainter &painter, QRect bounds, QColor background) {
	painter.save();
	painter.setClipRect(bounds);
	painter.setRenderHint(QPainter::Antialiasing);
	painter.setRenderHint(QPainter::SmoothPixmapTransform);
	painter.fillRect(bounds, background);
	const auto center = QPointF(bounds.center().x(), bounds.top() + bounds.height() * .52);
	QRadialGradient glow(center, bounds.height() * .85);
	glow.setColorAt(0., QColor(44, 160, 241, 38));
	glow.setColorAt(1., QColor(44, 160, 241, 0));
	painter.fillRect(bounds, glow);
	painter.setPen(QPen(QColor(64, 160, 230, 24), 1.));
	painter.setBrush(Qt::NoBrush);
	for (const auto factor : { .38, .59, .82 }) {
		const auto radius = bounds.height() * factor;
		painter.drawEllipse(center, radius, radius);
	}
	auto transparent = background;
	transparent.setAlpha(0);
	QLinearGradient fade(0, bounds.top(), 0, bounds.bottom());
	fade.setColorAt(0., background);
	fade.setColorAt(.18, transparent);
	fade.setColorAt(.68, transparent);
	fade.setColorAt(1., background);
	painter.fillRect(bounds, fade);
	const auto side = bounds.height() * .53;
	painter.drawImage(QRectF(center.x() - side / 2, center.y() - side / 2, side, side), AppIcon());
	painter.restore();
}

} // namespace Rovegram
