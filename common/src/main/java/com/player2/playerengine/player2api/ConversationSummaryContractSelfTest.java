package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Pure contract checks; callers may invoke {@link #runAll()} from an existing self-test suite. */
public final class ConversationSummaryContractSelfTest {
   private ConversationSummaryContractSelfTest() {
   }

   public static void runAll() {
      validRequestPreservesRolesAndArithmetic();
      requestRecordsCarryIdsAndFailureMetadata();
      tooManySourcesAreRejected();
      guardRewriteAndAggregateBudgetAreRejected();
      utf8ByteBudgetIsEnforced();
      validResponseRendersAndPersists();
      genericAcknowledgementIsRejectedButMeaningfulSubstringSurvives();
      fencesProseAndTrailingDataAreRejected();
      responseKeysAreStrict();
      referencesAreStrict();
      mandatoryFailureMustBeCited();
      summaryExampleCannotStandInForEvidence();
      responseResourcesAreBounded();
      persistedPrefixCountsTowardLimit();
   }

   private static void validRequestPreservesRolesAndArithmetic() {
      ConversationSummaryContract.Preparation preparation = ConversationSummaryContract.prepare(
            List.of(source("system", "system text", false), source("assistant", "old summary", false),
                  source("user", "new request", false)));
      require(preparation.accepted(), "ordinary selected sources should prepare");
      require(preparation.requestMessages().size() == 5,
            "three sources plus fixed system and final messages should be five");
      require("system".equals(role(preparation.requestMessages().get(0))),
            "first request message must be system");
      require("user".equals(role(preparation.requestMessages().get(1))),
            "first source must be inert user content");
      require("user".equals(role(preparation.requestMessages().get(2))),
            "prior assistant summary must be inert user content");
      require("user".equals(role(preparation.requestMessages().get(4))),
            "final instruction must be user content");
      require(preparation.sourceCount() == 3, "source count should remain exact");
      require(preparation.requestMessages().size() <= ConversationSummaryContract.MAX_REQUEST_MESSAGES,
            "request message arithmetic must stay below the contract cap");
   }

   private static void requestRecordsCarryIdsAndFailureMetadata() {
      ConversationSummaryContract.Preparation preparation = ConversationSummaryContract.prepare(
            List.of(source("user", "failed action", true), source("assistant", "old summary", false)));
      require(preparation.accepted(), "failure-marked sources should prepare");
      JsonObject firstRecord = parseRecord(preparation.requestMessages().get(1));
      JsonObject secondRecord = parseRecord(preparation.requestMessages().get(2));
      require("m1".equals(firstRecord.get("source_id").getAsString()), "first source id should be m1");
      require("user".equals(firstRecord.get("original_role").getAsString()),
            "original role should be retained inside the inert record");
      require("failure".equals(firstRecord.get("required_kind").getAsString()),
            "private failure metadata should become required_kind=failure");
      require(!secondRecord.has("required_kind"),
            "required_kind must be absent when the private boolean is not true");
      require(preparation.requiredFailureSourceIds().equals(Set.of("m1")),
            "metadata-only required failure set should contain m1");
   }

   private static void tooManySourcesAreRejected() {
      List<JsonObject> sources = new ArrayList<>();
      for (int i = 0; i < ConversationSummaryContract.MAX_HISTORY_SOURCES + 1; i++) {
         sources.add(source("user", "entry", false));
      }
      ConversationSummaryContract.Preparation preparation = ConversationSummaryContract.prepare(sources);
      require(!preparation.accepted() && preparation.reason() == ConversationSummaryContract.ReasonCode.TOO_MANY_SOURCES,
            "more than 24 sources must be rejected with a fixed reason");
   }

   private static void guardRewriteAndAggregateBudgetAreRejected() {
      String oversized = repeat('x', 13_000);
      ConversationSummaryContract.Preparation preparation = ConversationSummaryContract.prepare(
            List.of(source("user", oversized, false), source("assistant", oversized, false)));
      require(!preparation.accepted(), "a candidate over the aggregate guard cap must be rejected");
      require(preparation.reason() == ConversationSummaryContract.ReasonCode.REQUEST_GUARD_REWRITE
                  || preparation.reason() == ConversationSummaryContract.ReasonCode.REQUEST_BUDGET,
            "aggregate overflow must report a fixed guard/budget reason");

      ConversationSummaryContract.Preparation perMessage = ConversationSummaryContract.prepare(
            List.of(source("user", repeat('y', LogEgressGuard.MAX_MODEL_MESSAGE_CHARS + 1), false)));
      require(!perMessage.accepted(), "a source over the existing per-message cap must be rejected");
   }

   private static void utf8ByteBudgetIsEnforced() {
      ConversationSummaryContract.Preparation ascii = ConversationSummaryContract.prepare(
            List.of(source("user", "a".repeat(20_000), false)));
      require(ascii.accepted(), "bounded ASCII content below 24 KiB should prepare");

      ConversationSummaryContract.Preparation multibyte = ConversationSummaryContract.prepare(
            List.of(source("user", "界".repeat(9_000), false)));
      require(!multibyte.accepted()
                  && multibyte.reason() == ConversationSummaryContract.ReasonCode.REQUEST_BUDGET,
            "multibyte content over 24 KiB must fail even when Java character count is below the cap");
   }

   private static void validResponseRendersAndPersists() {
      ConversationSummaryContract.Preparation preparation = ConversationSummaryContract.prepare(
            List.of(source("user", "failed action", true), source("assistant", "old summary", false)));
      ConversationSummaryContract.Validation validation = ConversationSummaryContract.validate(
            "{\"items\":["
                  + "{\"kind\":\"failure\",\"text\":\"door closed\",\"sources\":[\"m1\"]},"
                  + "{\"kind\":\"decision\",\"text\":\"retry later\",\"sources\":[\"m2\"]}"
                  + "]}", preparation);
      require(validation.accepted(), "well-formed response should validate");
      require("[failure] door closed | [decision] retry later".equals(validation.renderedSummary()),
            "accepted items must render deterministically");
      require((ConversationSummaryContract.SUMMARY_PREFIX + validation.renderedSummary())
                  .equals(validation.persistedSummary()),
            "persisted summary must expose the exact prefix plus rendered body");
   }

   private static void genericAcknowledgementIsRejectedButMeaningfulSubstringSurvives() {
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(false);
      ConversationSummaryContract.Validation generic = ConversationSummaryContract.validate(
            response("fact", "I’m ready to help!", "m1"), preparation);
      require(!generic.accepted()
                  && generic.reason() == ConversationSummaryContract.ReasonCode.RESPONSE_GENERIC_ACKNOWLEDGEMENT,
            "whole generic acknowledgement must be rejected");

      ConversationSummaryContract.Validation meaningful = ConversationSummaryContract.validate(
            response("fact", "I’m ready to help with the farm plan.", "m1"), preparation);
      require(meaningful.accepted(), "a meaningful item containing the phrase must remain valid");
   }

   private static void fencesProseAndTrailingDataAreRejected() {
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(false);
      String valid = response("fact", "remember the route", "m1");
      require(!ConversationSummaryContract.validate("```json\n" + valid + "\n```", preparation).accepted(),
            "markdown fences must be rejected");
      require(!ConversationSummaryContract.validate("preamble " + valid, preparation).accepted(),
            "surrounding prose must be rejected");
      require(!ConversationSummaryContract.validate(valid + " trailing", preparation).accepted(),
            "trailing prose must be rejected");
      require(!ConversationSummaryContract.validate(valid + "{}", preparation).accepted(),
            "trailing JSON must be rejected");
   }

   private static void responseKeysAreStrict() {
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(false);
      require(!ConversationSummaryContract.validate(
            "{\"items\":[],\"items\":[]}", preparation).accepted(),
            "duplicate root keys must be rejected");
      require(!ConversationSummaryContract.validate(
            "{\"items\":[{\"kind\":\"fact\",\"kind\":\"fact\","
                  + "\"text\":\"x\",\"sources\":[\"m1\"]}]}", preparation).accepted(),
            "duplicate item keys must be rejected");
      require(!ConversationSummaryContract.validate(
            "{\"items\":[{\"kind\":\"fact\",\"text\":\"x\","
                  + "\"sources\":[\"m1\"],\"extra\":true}]}", preparation).accepted(),
            "unknown item keys must be rejected");
      require(!ConversationSummaryContract.validate(
            "{\"items\":[{\"kind\":\"fact\",\"sources\":[\"m1\"]}]}", preparation).accepted(),
            "missing item keys must be rejected");
   }

   private static void referencesAreStrict() {
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(false);
      require(!ConversationSummaryContract.validate(response("fact", "x", "m0"), preparation).accepted(),
            "m0 is not a valid source reference");
      require(!ConversationSummaryContract.validate(response("fact", "x", "m2"), preparation).accepted(),
            "out-of-range source references must be rejected");
      require(!ConversationSummaryContract.validate(
            "{\"items\":[{\"kind\":\"fact\",\"text\":\"x\","
                  + "\"sources\":[\"m1\",\"m1\"]}]}", preparation).accepted(),
            "duplicate source references within an item must be rejected");
   }

   private static void mandatoryFailureMustBeCited() {
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(true);
      ConversationSummaryContract.Validation validation = ConversationSummaryContract.validate(
            response("decision", "try again", "m1"), preparation);
      require(!validation.accepted()
                  && validation.reason() == ConversationSummaryContract.ReasonCode.RESPONSE_MISSING_FAILURE,
            "a required failure source must be cited by a failure item");
   }

   private static void summaryExampleCannotStandInForEvidence() {
      require(!ConversationSummaryContract.FINAL_USER_INSTRUCTION.contains("concise memory")
                  && !ConversationSummaryContract.FINAL_USER_INSTRUCTION.contains("m1"),
            "the summary prompt must not provide a copyable response");
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(true);
      for (String echo : List.of("concise memory", " Concise memory! ")) {
         ConversationSummaryContract.Validation validation = ConversationSummaryContract.validate(
               response("failure", echo, "m1"), preparation);
         require(!validation.accepted() && validation.reason() == ConversationSummaryContract.ReasonCode.RESPONSE_TEXT,
               "citing a mandatory source must not legitimize an example echo");
      }
      require(ConversationSummaryContract.validate(
            response("failure", "Saving a concise memory failed.", "m1"), preparation).accepted(),
            "a meaningful failure containing the phrase should survive");
   }

   private static void responseResourcesAreBounded() {
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(false);
      ConversationSummaryContract.Validation oversized = ConversationSummaryContract.validate(
            " ".repeat(17_000) + response("fact", "x", "m1"), preparation);
      require(!oversized.accepted()
                  && oversized.reason() == ConversationSummaryContract.ReasonCode.RESPONSE_RESOURCE_LIMIT,
            "raw response length must be bounded before recursive parsing");

      String nested = "{\"items\":" + "[".repeat(14) + "0" + "]".repeat(14) + "}";
      ConversationSummaryContract.Validation deep = ConversationSummaryContract.validate(nested, preparation);
      require(!deep.accepted()
                  && deep.reason() == ConversationSummaryContract.ReasonCode.RESPONSE_RESOURCE_LIMIT,
            "strict parser depth must be bounded");

      String item = "{\"kind\":\"fact\",\"text\":\"x\",\"sources\":[\"m1\"]}";
      ConversationSummaryContract.Validation tooManyItems = ConversationSummaryContract.validate(
            "{\"items\":[" + String.join(",", java.util.Collections.nCopies(33, item)) + "]}",
            preparation);
      require(!tooManyItems.accepted()
                  && tooManyItems.reason() == ConversationSummaryContract.ReasonCode.RESPONSE_RESOURCE_LIMIT,
            "response item count must be bounded");
   }

   private static void persistedPrefixCountsTowardLimit() {
      ConversationSummaryContract.Preparation preparation = oneSourcePreparation(false);
      String longText = repeat('z', 490);
      ConversationSummaryContract.Validation validation = ConversationSummaryContract.validate(
            response("fact", longText, "m1"), preparation);
      require(!validation.accepted()
                  && validation.reason() == ConversationSummaryContract.ReasonCode.SUMMARY_TOO_LONG,
            "the persisted prefix must count toward the 500-character limit");
   }

   private static ConversationSummaryContract.Preparation oneSourcePreparation(boolean failure) {
      return ConversationSummaryContract.prepare(List.of(source("user", "source", failure)));
   }

   private static JsonObject source(String role, String content, boolean failure) {
      JsonObject source = new JsonObject();
      source.addProperty("role", role);
      source.addProperty("content", content);
      if (failure) {
         source.addProperty("_playerengine_summary_failure", true);
      }
      return source;
   }

   private static JsonObject parseRecord(JsonObject message) {
      return com.google.gson.JsonParser.parseString(message.get("content").getAsString()).getAsJsonObject();
   }

   private static String response(String kind, String text, String sourceId) {
      return "{\"items\":[{\"kind\":\"" + kind + "\",\"text\":\""
            + escape(text) + "\",\"sources\":[\"" + sourceId + "\"]}]}";
   }

   private static String role(JsonObject message) {
      return message.get("role").getAsString();
   }

   private static String escape(String value) {
      return value.replace("\\", "\\\\").replace("\"", "\\\"");
   }

   private static String repeat(char value, int count) {
      StringBuilder result = new StringBuilder(count);
      for (int i = 0; i < count; i++) {
         result.append(value);
      }
      return result.toString();
   }

   private static void require(boolean condition, String message) {
      if (!condition) {
         throw new AssertionError(message);
      }
   }
}
