package org.telegram.messenger;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Display metadata only. SDK language tags remain the model identifiers. */
public final class RovegramTranslationModelCatalog {
    private static final Map<String, String> COUNTRIES = new HashMap<>();
    static {
        String mapping =
                "af:ZA,ar:SA,be:BY,bg:BG,bn:BD,ca:ES,cs:CZ,cy:GB,da:DK,de:DE,el:GR,en:GB,es:ES,et:EE,"
                + "fa:IR,fi:FI,fr:FR,ga:IE,gl:ES,gu:IN,he:IL,hi:IN,hr:HR,ht:HT,hu:HU,id:ID,is:IS,it:IT,"
                + "ja:JP,ka:GE,kn:IN,ko:KR,lt:LT,lv:LV,mk:MK,mr:IN,ms:MY,mt:MT,nl:NL,no:NO,pl:PL,pt:PT,"
                + "ro:RO,ru:RU,sk:SK,sl:SI,sq:AL,sv:SE,sw:TZ,ta:IN,te:IN,th:TH,tl:PH,tr:TR,uk:UA,ur:PK,vi:VN,zh:CN";
        for (String entry : mapping.split(",")) {
            String[] pair = entry.split(":");
            COUNTRIES.put(pair[0], pair[1]);
        }
    }

    private RovegramTranslationModelCatalog() {}

    public static String name(String tag, Locale locale) {
        String name = Locale.forLanguageTag(tag).getDisplayLanguage(locale);
        return name.isEmpty() ? tag : name;
    }

    /** Representative flag decoration, not a restriction on where a language is spoken. */
    public static String country(String tag) {
        return COUNTRIES.get(tag);
    }

    public static ArrayList<String> ordered(Collection<String> supported, Set<String> installed, Locale locale) {
        Set<String> unique = new HashSet<>(supported);
        unique.addAll(installed);
        ArrayList<String> result = new ArrayList<>(unique);
        Collator collator = Collator.getInstance(locale);
        result.sort((a, b) -> {
            if ("en".equals(a) != "en".equals(b))
                return "en".equals(a) ? -1 : 1;
            if (installed.contains(a) != installed.contains(b))
                return installed.contains(a) ? -1 : 1;
            int order = collator.compare(name(a, locale), name(b, locale));
            return order != 0 ? order : a.compareTo(b);
        });
        return result;
    }
}
