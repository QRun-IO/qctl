/*
 * All Rights Reserved
 *
 * Copyright (c) 2025. QRunIO.   Contact: contact@qrun.io
 *
 * THE CONTENTS OF THIS PROJECT ARE PROPRIETARY AND CONFIDENTIAL.
 * UNAUTHORIZED COPYING, TRANSFERRING, OR REPRODUCTION OF ANY PART OF THIS PROJECT, VIA ANY MEDIUM, IS STRICTLY PROHIBITED.
 *
 * The receipt or possession of the source code and/or any parts thereof does not convey or imply any right to use them
 * for any purpose other than the purpose for which they were provided to you.
 */

package io.qrun.qctl.core.cli.auth;


import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import io.qrun.qctl.core.auth.DeletionOutcome;
import io.qrun.qctl.core.output.Output;
import picocli.CommandLine;
import picocli.CommandLine.Model.CommandSpec;


/**
 * Ordered key/value report for auth commands, rendered as {@code key: value} text lines or a single JSON object.
 *
 * <p>Values never contain secret material; callers only add descriptive fields.</p>
 *
 * @since 0.2.1
 */
final class AuthReport
{
   static final String FORMAT_JSON = "json";
   static final String FORMAT_TEXT = "text";

   private final Map<String, Object> fields = new LinkedHashMap<>();
   private final List<String>        notes  = new ArrayList<>();



   /**
    * Adds or replaces a field. {@code null} values are rendered as {@code null} in JSON and {@code none} in text.
    *
    * @param key   field name
    * @param value field value (String, Number, Boolean, or a List of {@link DeletionOutcome})
    * @return this report
    */
   AuthReport put(String key, Object value)
   {
      fields.put(key, value);
      return this;
   }



   /**
    * Adds an informational note.
    *
    * @param note note text
    * @return this report
    */
   AuthReport note(String note)
   {
      notes.add(note);
      return this;
   }



   /**
    * Returns a field value.
    *
    * @param key field name
    * @return value or {@code null}
    */
   Object get(String key)
   {
      return fields.get(key);
   }



   /**
    * Returns the notes added so far.
    *
    * @return immutable copy of the notes
    */
   List<String> notes()
   {
      return List.copyOf(notes);
   }



   /**
    * Builds a JSON-friendly view of the report.
    *
    * @return ordered map of fields (deletion outcomes converted to maps) plus {@code notes} when present
    */
   Map<String, Object> asMap()
   {
      Map<String, Object> map = new LinkedHashMap<>();
      for(Map.Entry<String, Object> entry : fields.entrySet())
      {
         map.put(entry.getKey(), toJsonValue(entry.getValue()));
      }
      if(!notes.isEmpty())
      {
         map.put("notes", List.copyOf(notes));
      }
      return map;
   }



   /**
    * Prints the report in the requested format.
    *
    * @param out    destination stream
    * @param format {@code json} or {@code text} (anything else is treated as text)
    */
   void print(PrintStream out, String format)
   {
      if(FORMAT_JSON.equalsIgnoreCase(format))
      {
         Output.json(out, asMap());
         return;
      }
      for(Map.Entry<String, Object> entry : fields.entrySet())
      {
         Object value = entry.getValue();
         if(value instanceof List<?> list)
         {
            Output.text(out, entry.getKey() + ":");
            for(Object item : list)
            {
               Output.text(out, "  - " + (item instanceof DeletionOutcome outcome ? outcome.describe() : String.valueOf(item)));
            }
         }
         else
         {
            Output.text(out, entry.getKey() + ": " + (value == null ? "none" : value));
         }
      }
      for(String note : notes)
      {
         Output.text(out, "note: " + note);
      }
   }



   /**
    * Resolves the output format: an explicit command value wins, otherwise the root {@code --output} option.
    *
    * @param explicit command-level {@code --output} value (may be {@code null})
    * @param spec     injected command spec (may be {@code null} in tests)
    * @return {@code json} or {@code text}
    */
   static String resolveFormat(String explicit, CommandSpec spec)
   {
      if(explicit != null && !explicit.isBlank())
      {
         return normalizeFormat(explicit);
      }
      if(spec != null && spec.root() != null)
      {
         CommandLine root = spec.root().commandLine();
         if(root != null && root.getParseResult() != null && root.getParseResult().hasMatchedOption("--output"))
         {
            Object value = root.getParseResult().matchedOptionValue("--output", FORMAT_TEXT);
            return normalizeFormat(String.valueOf(value));
         }
      }
      return FORMAT_TEXT;
   }



   /**
    * Normalizes a format value.
    *
    * @param value raw format value
    * @return {@code json} for any case of "json", otherwise {@code text}
    */
   private static String normalizeFormat(String value)
   {
      return FORMAT_JSON.equals(value.trim().toLowerCase(Locale.ROOT)) ? FORMAT_JSON : FORMAT_TEXT;
   }



   /**
    * Converts report values into JSON-serializable structures.
    *
    * @param value raw value
    * @return JSON-friendly value
    */
   private static Object toJsonValue(Object value)
   {
      if(value instanceof List<?> list)
      {
         List<Object> converted = new ArrayList<>();
         for(Object item : list)
         {
            if(item instanceof DeletionOutcome outcome)
            {
               Map<String, Object> entry = new LinkedHashMap<>();
               entry.put("store", outcome.store());
               entry.put("status", outcome.status().name().toLowerCase(Locale.ROOT));
               entry.put("detail", outcome.detail().isEmpty() ? null : outcome.detail());
               converted.add(entry);
            }
            else
            {
               converted.add(item);
            }
         }
         return converted;
      }
      return value;
   }
}
