package de.vptr.nucleus.core.fill;

/**
 * Where a fill stands: {@link Waiting}, then perhaps {@link Arriving}, and in the end {@link Published} or
 * {@link Failed}. A fill that only descriptions asked for can also end as {@link Arriving}.
 */
sealed interface FillState permits Waiting, Content, Failed {
}
