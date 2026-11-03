package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.routing.ModelChoiceChecks.Outcome;
import com.player2.playerengine.player2api.routing.RoutingTestSupport.CatalogModel;
import com.player2.playerengine.player2api.routing.RoutingTestSupport.Provider;

import java.util.List;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;

/**
 * The Model checks for one choice (format, not Google, patron-only only for patrons, no frontier ids, unknown ids
 * accepted but flagged), driven against the shipped lists and every id and provider id of the catalog fixture.
 */
public final class ModelChoiceChecksSelfTest {

    private ModelChoiceChecksSelfTest() {
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("ModelChoiceChecksSelfTest: all checks passed");
    }

    static void runAll() {
        BuiltinSuggestionData data = RoutingTestSupport.builtin();
        format(data);
        google(data);
        patronOnly(data);
        frontier(data);
        unknown(data);
        wholeCatalog(data);
    }

    private static Outcome np(BuiltinSuggestionData data, String id) {
        return ModelChoiceChecks.check(id, false, data);
    }

    private static Outcome p(BuiltinSuggestionData data, String id) {
        return ModelChoiceChecks.check(id, true, data);
    }

    private static void format(BuiltinSuggestionData data) {
        String ascii128 = "m".repeat(128);
        String twoByte64 = "é".repeat(64); // 64 characters, 128 UTF-8 bytes
        for (String bad : new String[] {"", "m".repeat(129), twoByte64 + "m", "with space", "tab\tid", "new\nline",
                "nul\u0000id", " leading", "trailing ", "nbsp id", "ideographic　space", "\u0085next"}) {
            checkEquals(Outcome.BAD_FORMAT, np(data, bad), "format rejects <" + bad.replaceAll("\\p{Cntrl}", "?") + ">");
            checkEquals(Outcome.BAD_FORMAT, p(data, bad), "format rejects in the patron column too");
        }
        check(np(data, ascii128).accepted(), "128 ASCII bytes accepted");
        check(np(data, twoByte64).accepted(), "64 two-byte characters (128 bytes) accepted");
        check(p(data, ascii128).accepted(), "128 bytes accepted for patrons");
    }

    private static void google(BuiltinSuggestionData data) {
        for (String id : new String[] {"gemini_3_5_flash", "Gemma_x", "GEMINI-3", "gemma_4_31b_it"}) {
            checkEquals(Outcome.GOOGLE, np(data, id), id + " rejected for non-patrons");
            checkEquals(Outcome.GOOGLE, p(data, id), id + " rejected for patrons");
        }
        checkEquals(Outcome.OK, np(data, "claude-haiku-5-5"),
                "Claude Haiku (served by Google Vertex, made by Anthropic) passes");
    }

    private static void patronOnly(BuiltinSuggestionData data) {
        checkEquals(Outcome.PATRON_ONLY_FOR_NON_PATRON, np(data, "glm_5_3"), "glm_5_3 is patron-only");
        checkEquals(Outcome.PATRON_ONLY_FOR_NON_PATRON, np(data, "glm_5_3__inceptron"),
                "a provider id of a patron-only model is patron-only");
        check(np(data, "glm_5_3_flash").accepted(), "glm_5_3_flash is a different, open model");
        check(np(data, "glm_5_3_flash__x").accepted(),
                "a provider of the open glm_5_3_flash model is not patron-only");
        checkEquals(Outcome.OK, p(data, "glm_5_3"), "glm_5_3 accepted as a patron choice");
        check(p(data, "glm_5_3__inceptron").accepted(), "a provider id of a patron model accepted for patrons");
        checkEquals(Outcome.OK, p(data, "deepseek_v4_pro"), "deepseek_v4_pro accepted for patrons");
        checkEquals(Outcome.PATRON_ONLY_FOR_NON_PATRON, np(data, "deepseek_v4_pro"), "but not for non-patrons");
    }

    private static void frontier(BuiltinSuggestionData data) {
        for (String id : new String[] {"claude-opus-5-5", "claude-opus-5-5__anthropic", "gpt_6_astra",
                "claude-fable-5-1"}) {
            checkEquals(Outcome.FRONTIER, p(data, id), id + " rejected in the patron column");
            check(!np(data, id).accepted(), id + " rejected in the non-patron column");
        }
    }

    private static void unknown(BuiltinSuggestionData data) {
        checkEquals(Outcome.UNCHECKED, np(data, "brand_new_model"), "unknown id accepted but flagged (non-patron)");
        checkEquals(Outcome.UNCHECKED, p(data, "brand_new_model"), "unknown id accepted but flagged (patron)");
        check(Outcome.UNCHECKED.accepted() && Outcome.OK.accepted(), "UNCHECKED and OK are accepted");
        check(!Outcome.BAD_FORMAT.accepted() && !Outcome.GOOGLE.accepted() && !Outcome.FRONTIER.accepted()
                && !Outcome.PATRON_ONLY_FOR_NON_PATRON.accepted(), "rejections are not accepted");
        check(Outcome.UNCHECKED.reason().contains("not checked"), "the warning says it was not checked");
        checkEquals(Outcome.OK, np(data, "deepseek_v4_1_flash__atlascloud"), "a shipped surge target is known");
    }

    /** Every catalog id and provider id gets the verdict the catalog facts demand. */
    private static void wholeCatalog(BuiltinSuggestionData data) {
        List<CatalogModel> catalog = RoutingTestSupport.catalog();
        for (CatalogModel model : catalog) {
            List<String> ids = new java.util.ArrayList<>();
            ids.add(model.id());
            for (Provider provider : model.providers()) {
                ids.add(provider.id());
            }
            boolean google = model.id().startsWith("gemini") || model.id().startsWith("gemma");
            boolean frontier = model.price() >= 3.70;
            for (String id : ids) {
                boolean expectedNonPatron = !google && !frontier && !model.patronOnly();
                boolean expectedPatron = !google && !frontier;
                checkEquals(expectedNonPatron, np(data, id).accepted(), "non-patron verdict for " + id);
                checkEquals(expectedPatron, p(data, id).accepted(), "patron verdict for " + id);
            }
        }
    }
}
