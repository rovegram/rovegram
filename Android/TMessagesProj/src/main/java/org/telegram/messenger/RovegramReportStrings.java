package org.telegram.messenger;

import java.util.Locale;

/**
 * Translate known server-provided English report labels for display only.
 * Opaque option bytes, ordering, comment text and report requests must never be modified.
 * Unknown labels retain the server text rather than guessing a different report category.
 */
public final class RovegramReportStrings {
    private RovegramReportStrings() {}

    public static String text(String raw) {
        if (raw == null)
            return "";
        String key = raw.trim()
                             .toLowerCase(Locale.ROOT)
                             .replace('’', '\'')
                             .replaceAll("[.!?:]+$", "")
                             .replaceAll("\\s+", " ");
        int resource;
        switch (key) {
        case "spam":
            resource = R.string.ReportChatSpam;
            break;
        case "fake":
        case "fake account":
        case "impersonation":
            resource = R.string.ReportChatFakeAccount;
            break;
        case "violencia":
        case "violence":
            resource = R.string.ReportChatViolence;
            break;
        case "pornography":
        case "adult content":
            resource = R.string.ReportChatPornography;
            break;
        case "abuso infantil":
        case "child abuse":
        case "child sexual abuse":
            resource = R.string.ReportChatChild;
            break;
        case "drugs":
        case "illegal drugs":
            resource = R.string.ReportChatIllegalDrugs;
            break;
        case "datos personales":
        case "personal details":
        case "personal data":
        case "doxxing":
        case "doxing":
            resource = R.string.ReportChatPersonalDetails;
            break;
        case "otro":
        case "other":
        case "something else":
            resource = R.string.ReportChatOther;
            break;
        case "estafa o fraude":
        case "fraud":
            resource = R.string.ScamMessage;
            break;
        case "scam":
        case "scam or spam":
        case "spam or scam":
            resource = R.string.RovegramReportScamSpam;
            break;
        case "derechos de autor":
        case "copyright":
        case "copyright infringement":
            resource = R.string.RovegramReportCopyright;
            break;
        case "terrorism":
        case "terrorist content":
            resource = R.string.RovegramReportTerrorism;
            break;
        case "bienes y servicios ilegales":
        case "illegal goods":
        case "illegal goods and services":
            resource = R.string.RovegramReportIllegalGoods;
            break;
        case "violence and gore":
        case "graphic violence":
            resource = R.string.RovegramReportViolenceGore;
            break;
        case "hate speech":
        case "hate or discrimination":
            resource = R.string.RovegramReportHate;
            break;
        case "animal abuse":
            resource = R.string.RovegramReportAnimalAbuse;
            break;
        case "no me gusta":
        case "i don't like it":
        case "i don't like this ad":
            resource = R.string.RovegramReportDislike;
            break;
        case "irrelevant":
        case "not relevant":
            resource = R.string.RovegramReportIrrelevant;
            break;
        case "sexual content":
            resource = R.string.RovegramReportSexualContent;
            break;
        case "¿cuál es el problema":
        case "cuál es el problema":
        case "what is the problem":
        case "choose a reason":
        case "choose a reason for reporting":
        case "why are you reporting this":
        case "what are you reporting":
        case "report reason":
        case "reason for reporting":
            resource = R.string.RovegramReportChooseReason;
            break;
        case "contenido ilegal para adultos":
        case "illegal adult content":
            resource = R.string.RovegramReportIllegalAdult;
            break;
        case "no es ilegal, pero debe eliminarse":
        case "not illegal, but must be taken down":
        case "not illegal, but should be removed":
            resource = R.string.RovegramReportRemoveOther;
            break;
        default:
            return raw;
        }
        return LocaleController.getString(resource);
    }
}
