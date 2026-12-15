#include "core/rovegram_build_info.h"
#include "lang/translate_rovegram_install.h"

#include <QtCore/QCommandLineParser>
#include <QtCore/QCoreApplication>
#include <QtCore/QDir>
#include <QtCore/QFileInfo>
#include <QtCore/QJsonDocument>
#include <QtCore/QPluginLoader>
#include <Windows.h>
#include <cstdio>
#include <exception>

Q_IMPORT_PLUGIN(QSchannelBackend)

int main(int argc, char **argv) {
    QCoreApplication app(argc, argv);
    QCommandLineParser parser;
    parser.addOption(QCommandLineOption(QStringLiteral("identity")));
    parser.addOption(QCommandLineOption(QStringLiteral("translation-runtime")));
    parser.addOption(QCommandLineOption(QStringLiteral("root"),
        QStringLiteral("Portable directory"), QStringLiteral("path")));
    parser.process(app);
    if (parser.isSet(QStringLiteral("identity"))) {
        std::puts(QJsonDocument(Rovegram::BuildIdentity()).toJson(QJsonDocument::Compact).constData());
        return 0;
    }
    const auto root = QFileInfo(parser.value(QStringLiteral("root"))).canonicalFilePath();
    if (!parser.isSet(QStringLiteral("translation-runtime"))
        || root.isEmpty() || QFileInfo(root).isRoot()
        || root.compare(QFileInfo(app.applicationDirPath()).canonicalFilePath(), Qt::CaseInsensitive)
        || (GetFileAttributesW(root.toStdWString().c_str()) & FILE_ATTRIBUTE_REPARSE_POINT)) {
        return 1;
    }
    try {
        return Rovegram::InstallTranslationRuntime(root);
    } catch (const std::exception &error) {
        std::fprintf(stderr, "%s\n", error.what());
        return 1;
    }
}
