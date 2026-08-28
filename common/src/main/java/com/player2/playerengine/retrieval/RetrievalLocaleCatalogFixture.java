package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.locale.RetrievalLocaleCatalog;

import java.util.List;
import java.util.Map;

/** Package-scoped in-memory v2 fixture builder; no classpath pack ownership. */
public final class RetrievalLocaleCatalogFixture {
    private RetrievalLocaleCatalogFixture() {}

    public static RetrievalLocaleCatalog.V2Catalog single(String locale, String alias,
                                                            String gloss, String slotTerm) {
        String id = CanonicalCommandContracts.retrievableIds().iterator().next();
        CanonicalCommandContracts.Intent intent = CanonicalCommandContracts.require(id);
        RetrievalLocaleCatalog.V2Phrase aliasPhrase = new RetrievalLocaleCatalog.V2Phrase(alias, List.of("PRIMARY"), null);
        RetrievalLocaleCatalog.V2Phrase glossPhrase = new RetrievalLocaleCatalog.V2Phrase(gloss, List.of("PRIMARY"), null);
        RetrievalLocaleCatalog.V2Phrase slotPhrase = new RetrievalLocaleCatalog.V2Phrase(slotTerm, List.of("PRIMARY"), null);
        RetrievalLocaleCatalog.V2Slot slot = new RetrievalLocaleCatalog.V2Slot("item", List.of(slotPhrase), null);
        RetrievalLocaleCatalog.V2Provenance provenance = new RetrievalLocaleCatalog.V2Provenance(
                "fixture-author", "fixture-fluent", "fixture-blind", "fixture-adjudication");
        RetrievalLocaleCatalog.V2CommandRow row = new RetrievalLocaleCatalog.V2CommandRow(id,
                intent.sourceIntentRevision(), intent.canonicalContractHash(), List.of(aliasPhrase),
                List.of(glossPhrase), List.of(slot), 1, provenance);
        return new RetrievalLocaleCatalog.V2Catalog(2, locale, "1.0.0", Map.of(id, row),
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    }
}
