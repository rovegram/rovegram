package org.telegram.messenger;

import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentifier;

/** Language identification facade; SDK initialization must never block message binding. */
public class LanguageDetector {
    public interface StringCallback {
        void run(String str);
    }

    public interface ExceptionCallback {
        void run(Exception e);
    }

    public static boolean hasSupport() {
        return true;
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail) {
        detectLanguage(text, onSuccess, onFail, false);
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail,
                                      boolean initializeFirst) {
        // identifyLanguage is asynchronous, but getClient may synchronously read and verify JAR resources.
        Utilities.globalQueue.postRunnable(() -> identify(text, onSuccess, onFail, initializeFirst));
    }

    private static void identify(String text, StringCallback onSuccess, ExceptionCallback onFail,
                                 boolean initializeFirst) {
        LanguageIdentifier identifier = null;
        try {
            if (initializeFirst) {
                com.google.mlkit.common.sdkinternal.MlKitContext.zza(ApplicationLoader.applicationContext);
            }
            identifier = LanguageIdentification.getClient();
            final LanguageIdentifier active = identifier;
            identifier.identifyLanguage(text)
                    .addOnSuccessListener(language -> AndroidUtilities.runOnUIThread(() -> {
                        if (onSuccess != null) {
                            onSuccess.run(language);
                        }
                    }))
                    .addOnFailureListener(error -> failed(onFail, error))
                    .addOnCompleteListener(task -> close(active));
        } catch (IllegalStateException error) {
            close(identifier);
            if (!initializeFirst) {
                // A single initialization retry stays on the worker; callbacks remain on the UI thread.
                identify(text, onSuccess, onFail, true);
            } else {
                failed(onFail, error);
                FileLog.e(error, false);
            }
        } catch (Exception error) {
            close(identifier);
            failed(onFail, error);
            FileLog.e(error);
        } catch (Throwable error) {
            close(identifier);
            failed(onFail, null);
            FileLog.e(error, false);
        }
    }

    private static void failed(ExceptionCallback callback, Exception error) {
        if (callback != null) {
            AndroidUtilities.runOnUIThread(() -> callback.run(error));
        }
    }

    private static void close(LanguageIdentifier identifier) {
        if (identifier != null) {
            try {
                identifier.close();
            } catch (RuntimeException error) {
                FileLog.e(error, false);
            }
        }
    }
}
