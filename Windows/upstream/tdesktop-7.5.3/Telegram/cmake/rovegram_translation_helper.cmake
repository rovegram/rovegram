if (WIN32)
    add_executable(RoveTranslation)
    init_target(RoveTranslation)
    target_sources(RoveTranslation PRIVATE
        ${src_loc}/_other/rovegram_translation_helper.cpp
        ${src_loc}/platform/win/rovegram_layout.cpp
        ${src_loc}/lang/translate_rovegram_install.cpp)
    target_include_directories(RoveTranslation PRIVATE ${src_loc})
    target_link_libraries(RoveTranslation PRIVATE desktop-app::external_qt desktop-app::external_openssl dnsapi "${qt_loc}/plugins/tls/qschannelbackend$<$<CONFIG:Debug>:d>.lib")
    set_target_properties(RoveTranslation PROPERTIES RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR})
    add_dependencies(Telegram RoveTranslation)
endif()
