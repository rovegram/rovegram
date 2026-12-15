#pragma once

#include "core/rovegram_version.h"

#include <QtCore/QJsonObject>

namespace Rovegram {

inline QJsonObject BuildIdentity() {
	return {
		{ "schemaVersion", 1 },
		{ "versionCode", BuildNumber },
		{ "versionName", QString::fromLatin1(ProductVersion) },
		{ "clientChannel", QString::fromLatin1(UpdateChannel) },
	};
}

} // namespace Rovegram
