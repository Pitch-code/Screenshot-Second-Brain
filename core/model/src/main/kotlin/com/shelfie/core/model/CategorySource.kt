package com.shelfie.core.model

/**
 * Who owns a screenshot's current category.
 *
 * These names are persisted in Room. They are deliberately explicit and must
 * remain stable; adding a source is safe, but renaming one requires a migration.
 */
enum class CategorySource {
    /** Chosen by the weighted text-signal classifier. */
    AUTOMATIC_TEXT,

    /** Chosen by the entity-only fallback when text signals were inconclusive. */
    AUTOMATIC_ENTITY,

    /** Chosen by the on-device image-label fallback. */
    AUTOMATIC_VISUAL,

    /** Chosen by a persisted user rule. */
    USER_RULE,

    /** Chosen directly by the user and protected from automatic replacement. */
    MANUAL,

    /** No category owner; the screenshot remains in NOT_SORTED. */
    UNSORTED,
}
