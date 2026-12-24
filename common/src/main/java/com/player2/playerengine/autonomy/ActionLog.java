package com.player2.playerengine.autonomy;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** A companion's last actions, newest first. In memory only. */
public final class ActionLog {
   public static final int MAX_ENTRIES = 8;
   public static final int MAX_LINE_CHARS = 200;
   /** Of the note after "done, but: " or "done, result: ". */
   public static final int MAX_DONE_NOTE_CHARS = 120;
   /** The note of a {@code CANCELLED} command that never began. */
   static final String BEFORE_START = "before it started";
   /** The start of a {@code DONE} note that names a shortcoming; every other {@code DONE} note is a result. */
   static final String BUT = "but: ";
   static final String RESULT = "result: ";
   private static final int MIN_COMMAND_CHARS = 60;

   /** One run's note and the server tick at which it was last recorded. */
   public record Entry(long runId, CommandNote note, long tick) {}

   private final List<Entry> entries = new ArrayList<>();

   /** Adds the entry of a run, or corrects the one that run already has. It is the newest one then. */
   public synchronized void record(long runId, CommandNote note, long serverTick) {
      for (Iterator<Entry> old = entries.iterator(); old.hasNext();) {
         Entry entry = old.next();
         if (entry.runId() == runId) {
            // The cancel that follows a replacement says less than the replacement.
            if (entry.note().result() == CommandNote.Result.REPLACED
                  && note.result() == CommandNote.Result.CANCELLED) {
               return;
            }
            old.remove();
         }
      }
      entries.add(0, new Entry(runId, note, serverTick));
      if (entries.size() > MAX_ENTRIES) {
         entries.remove(MAX_ENTRIES);
      }
   }

   public synchronized List<Entry> entries() {
      return List.copyOf(entries);
   }

   /** The bounded model-facing lines of {@code lastActions}. */
   public synchronized List<String> lines(long serverTick) {
      return entries.stream().map(entry -> line(entry, serverTick)).toList();
   }

   private static String line(Entry entry, long serverTick) {
      String command = oneLine(entry.note().command());
      if (command.isEmpty()) {
         command = "command";
      }
      String age = ", " + Math.max(0L, serverTick - entry.tick()) / 20L + " s ago";
      int room = MAX_LINE_CHARS - 2 - age.length();
      String result = cut(resultText(entry.note()), room - Math.min(command.length(), MIN_COMMAND_CHARS));
      return cut(command, room - result.length()) + ": " + result + age;
   }

   private static String resultText(CommandNote note) {
      String text = oneLine(note.note());
      return switch (note.result()) {
         case RUNNING -> "running";
         case DONE -> text.isEmpty() ? "done" : "done, " + doneNote(text);
         case FAILED -> text.isEmpty() ? "failed" : "failed: " + text;
         case REFUSED -> text.isEmpty() ? "refused" : "refused: " + text;
         case CANCELLED -> text.equals(BEFORE_START) ? "cancelled " + BEFORE_START : "cancelled";
         case REPLACED -> "replaced by another job";
         case NO_REPORT -> "ended without a report";
      };
   }

   private static String doneNote(String text) {
      String kind = text.startsWith(BUT) ? BUT : RESULT;
      return kind + cut(text.startsWith(kind) ? text.substring(kind.length()) : text, MAX_DONE_NOTE_CHARS);
   }

   static String oneLine(String text) {
      return text == null ? "" : text.replaceAll("\\s+", " ").strip();
   }

   static String cut(String text, int maxChars) {
      return text.length() <= maxChars ? text : text.substring(0, Math.max(0, maxChars - 3)) + "...";
   }
}
