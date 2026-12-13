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

package io.qrun.qctl.core.auth;


import java.util.Collection;
import java.util.Objects;


/**
 * Result of attempting to remove a credential from one concrete credential store.
 *
 * @param store  name of the store that was cleaned (for example {@code macos-keychain})
 * @param status distinct deletion outcome
 * @param detail human-readable detail (failure reason or note); never contains secret values
 * @since 0.2.1
 */
public record DeletionOutcome(String store, Status status, String detail)
{
   /**
    * Distinct outcomes of a credential deletion attempt.
    */
   public enum Status
   {
      /** A credential was present and has been removed (and verified absent). */
      DELETED,
      /** No credential was present in the store. */
      ABSENT,
      /** Deletion failed or removal could not be verified. */
      FAILED
   }



   /**
    * Canonical constructor validating required fields.
    *
    * @param store  store name
    * @param status outcome status
    * @param detail optional detail (normalized to empty string)
    */
   public DeletionOutcome
   {
      Objects.requireNonNull(store, "store");
      Objects.requireNonNull(status, "status");
      detail = detail == null ? "" : detail;
   }



   /**
    * Creates a {@link Status#DELETED} outcome.
    *
    * @param store store name
    * @return outcome
    */
   public static DeletionOutcome deleted(String store)
   {
      return new DeletionOutcome(store, Status.DELETED, "");
   }



   /**
    * Creates an {@link Status#ABSENT} outcome.
    *
    * @param store store name
    * @return outcome
    */
   public static DeletionOutcome absent(String store)
   {
      return new DeletionOutcome(store, Status.ABSENT, "");
   }



   /**
    * Creates an {@link Status#ABSENT} outcome with an explanatory note.
    *
    * @param store store name
    * @param note  explanatory note (for example "secret-tool not installed")
    * @return outcome
    */
   public static DeletionOutcome absent(String store, String note)
   {
      return new DeletionOutcome(store, Status.ABSENT, note);
   }



   /**
    * Creates a {@link Status#FAILED} outcome.
    *
    * @param store  store name
    * @param detail failure reason
    * @return outcome
    */
   public static DeletionOutcome failed(String store, String detail)
   {
      return new DeletionOutcome(store, Status.FAILED, detail);
   }



   /**
    * Returns whether this outcome represents a failure.
    *
    * @return {@code true} if {@link Status#FAILED}
    */
   public boolean isFailure()
   {
      return status == Status.FAILED;
   }



   /**
    * Returns whether any of the given outcomes failed.
    *
    * @param outcomes outcomes to inspect
    * @return {@code true} if at least one outcome is {@link Status#FAILED}
    */
   public static boolean anyFailed(Collection<DeletionOutcome> outcomes)
   {
      return outcomes.stream().anyMatch(DeletionOutcome::isFailure);
   }



   /**
    * Renders a concise single-line description without secret material.
    *
    * @return description such as {@code macos-keychain: deleted}
    */
   public String describe()
   {
      String base = store + ": " + status.name().toLowerCase(java.util.Locale.ROOT);
      return detail.isEmpty() ? base : base + " (" + detail + ")";
   }
}
