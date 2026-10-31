#pragma once
#include "Db.h"
#include <QObject>
#include <QVariant>
#ifdef Q_OS_ANDROID
#include <QJniObject>
#include <QCoreApplication>
#endif

// Tiny persistent key/value store for QML (window size, last page, panel state).
class UiState : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool mobile READ mobile CONSTANT)
public:
    using QObject::QObject;
    // True on phones/tablets. LUMEN_MOBILE=1 forces the touch UI on a desktop build (used for screenshots and testing).
    static bool isMobile()
    {
#if defined(Q_OS_ANDROID) || defined(Q_OS_IOS)
        return true;
#else
        return qEnvironmentVariableIntValue("LUMEN_MOBILE") > 0;
#endif
    }
    bool mobile() const { return isMobile(); }
    // Back at the top level: send the app to the background instead of closing it, so music keeps playing
    // (closing the Qt activity ends the whole process). False where that does not apply; the caller then closes.
    Q_INVOKABLE bool moveToBackground() const
    {
#ifdef Q_OS_ANDROID
        QJniObject activity = QNativeInterface::QAndroidApplication::context();
        if (!activity.isValid()) return false;
        return activity.callMethod<jboolean>("moveTaskToBack", "(Z)Z", jboolean(true));
#else
        return false;
#endif
    }
    Q_INVOKABLE int intValue(const QString& key, int def) const { return Db::get().kv("ui." + key, QString::number(def)).toInt(); }
    Q_INVOKABLE QString stringValue(const QString& key, const QString& def) const { return Db::get().kv("ui." + key, def); }
    Q_INVOKABLE bool boolValue(const QString& key, bool def) const { return Db::get().kv("ui." + key, def ? "1" : "0") == "1"; }
    Q_INVOKABLE void set(const QString& key, const QVariant& v) { Db::get().setKv("ui." + key, v.typeId() == QMetaType::Bool ? (v.toBool() ? "1" : "0") : v.toString()); }
};
