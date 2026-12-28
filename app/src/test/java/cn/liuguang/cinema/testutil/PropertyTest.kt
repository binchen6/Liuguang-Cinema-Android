package cn.liuguang.cinema.testutil

import kotlin.random.Random

/** Deterministic, zero-dependency property-based testing helper with shrinking. */
object PropertyTest {
    private val defaultSeed: Long = System.getenv("PBT_SEED")?.toLongOrNull() ?: 20261228L
    private val defaultTrials: Int = System.getenv("PBT_TRIALS")?.toIntOrNull()?.coerceIn(10, 5000) ?: 250

    fun interface Shrinker<T> {
        fun shrink(value: T): Sequence<T>
    }

    class Gen<T>(
        val generate: (Random, Int) -> T,
        val shrink: (T) -> Sequence<T> = { emptySequence() }
    ) {
        fun <R> map(transform: (T) -> R): Gen<R> = Gen({ r, s -> transform(generate(r, s)) })
        fun filter(predicate: (T) -> Boolean): Gen<T> = Gen({ r, s ->
            repeat(64) {
                val value = generate(r, s)
                if (predicate(value)) return@Gen value
            }
            error("Gen.filter exhausted 64 attempts")
        }, { v -> shrink(v).filter(predicate) })
    }

    object Gens {
        fun int(min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE): Gen<Int> = Gen(
            generate = { r, _ ->
                if (min == max) min
                else when (r.nextInt(10)) {
                    0 -> min
                    1 -> max
                    2 -> if (0 in min..max) 0 else min
                    3 -> if (1 in min..max) 1 else max
                    4 -> if (-1 in min..max) -1 else min
                    else -> {
                        val range = max.toLong() - min.toLong() + 1L
                        (min.toLong() + (r.nextLong() and Long.MAX_VALUE) % range).toInt()
                    }
                }
            },
            shrink = { v ->
                sequence {
                    if (v != 0 && 0 in min..max) yield(0)
                    if (v != min) yield(min)
                    var step = (v - min) / 2
                    while (step > 0 && v - step >= min) {
                        yield(v - step)
                        step /= 2
                    }
                }
            }
        )

        fun long(min: Long = 0L, max: Long = 1_000_000L): Gen<Long> = Gen(
            generate = { r, _ ->
                if (min == max) min
                else when (r.nextInt(10)) {
                    0 -> min
                    1 -> max
                    2 -> if (0L in min..max) 0L else min
                    3 -> if (1L in min..max) 1L else max
                    else -> {
                        val span = max - min
                        if (span <= 0L) min
                        else min + ((r.nextLong() and Long.MAX_VALUE) % (span + 1L))
                    }
                }
            },
            shrink = { v ->
                sequence {
                    if (v != min) yield(min)
                    val half = min + (v - min) / 2L
                    if (half != v && half >= min) yield(half)
                }
            }
        )

        fun boolean(): Gen<Boolean> = Gen({ r, _ -> r.nextBoolean() }, { if (it) sequenceOf(false) else emptySequence() })

        fun <T> oneOf(vararg values: T): Gen<T> {
            require(values.isNotEmpty())
            return Gen(
                generate = { r, _ -> values[r.nextInt(values.size)] },
                shrink = { v -> if (v != values[0]) sequenceOf(values[0]) else emptySequence() }
            )
        }

        fun string(
            alphabet: String = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-./:?=&%[] ",
            minLen: Int = 0,
            maxLen: Int = 48
        ): Gen<String> = Gen(
            generate = { r, size ->
                val cap = minOf(maxLen, minLen + maxOf(1, size))
                val len = if (cap <= minLen) minLen else r.nextInt(minLen, cap + 1)
                buildString(len) {
                    repeat(len) { append(alphabet[r.nextInt(alphabet.length)]) }
                }
            },
            shrink = { s ->
                sequence {
                    if (s.length > minLen) {
                        if (minLen == 0) yield("")
                        yield(s.substring(0, maxOf(minLen, s.length / 2)))
                        yield(s.dropLast(1))
                        yield(s.drop(1))
                    }
                }
            }
        )

        fun unicodeString(maxLen: Int = 48): Gen<String> = string(
            alphabet = "abcXYZ0129你好世界电影剧集第集季未知年份-_:./?#[]@()（）【】$&\t\n ",
            minLen = 0,
            maxLen = maxLen
        )

        fun <T> listOf(item: Gen<T>, minSize: Int = 0, maxSize: Int = 20): Gen<List<T>> = Gen(
            generate = { r, size ->
                val cap = minOf(maxSize, minSize + maxOf(1, size))
                val count = if (cap <= minSize) minSize else r.nextInt(minSize, cap + 1)
                List(count) { item.generate(r, size) }
            },
            shrink = { list ->
                sequence {
                    if (list.size > minSize) {
                        if (minSize == 0) yield(emptyList())
                        yield(list.take(maxOf(minSize, list.size / 2)))
                        yield(list.dropLast(1))
                    }
                }
            }
        )

        fun bytes(minLen: Int = 0, maxLen: Int = 2048): Gen<ByteArray> = Gen(
            generate = { r, size ->
                val cap = minOf(maxLen, minLen + maxOf(1, size * 16))
                val len = if (cap <= minLen) minLen else r.nextInt(minLen, cap + 1)
                ByteArray(len).also { r.nextBytes(it) }
            },
            shrink = { arr ->
                sequence {
                    if (arr.size > minLen) {
                        yield(arr.copyOf(maxOf(minLen, arr.size / 2)))
                    }
                }
            }
        )
    }

    fun <A> forAll(
        genA: Gen<A>,
        trials: Int = defaultTrials,
        seed: Long = defaultSeed,
        label: String = "property",
        check: (A) -> Unit
    ) {
        val random = Random(seed)
        repeat(trials) { i ->
            val value = genA.generate(random, i % 32 + 1)
            try {
                check(value)
            } catch (failure: Throwable) {
                var best = value
                var bestErr = failure
                var steps = 0
                var improved = true
                while (improved && steps < 40) {
                    improved = false
                    for (cand in genA.shrink(best).take(16)) {
                        steps++
                        try {
                            check(cand)
                        } catch (candErr: Throwable) {
                            best = cand
                            bestErr = candErr
                            improved = true
                            break
                        }
                    }
                }
                throw AssertionError(
                    "Property '$label' failed on trial #$i (seed=$seed), shrunk counterexample=<$best>: ${bestErr.message}",
                    bestErr
                )
            }
        }
    }

    fun <A, B> forAll(
        genA: Gen<A>,
        genB: Gen<B>,
        trials: Int = defaultTrials,
        seed: Long = defaultSeed,
        label: String = "property",
        check: (A, B) -> Unit
    ) = forAll(
        Gen(
            generate = { r, s -> genA.generate(r, s) to genB.generate(r, s) },
            shrink = { (a, b) ->
                genA.shrink(a).map { it to b } + genB.shrink(b).map { a to it }
            }
        ),
        trials,
        seed,
        label
    ) { (a, b) -> check(a, b) }

    fun <A, B, C> forAll(
        genA: Gen<A>,
        genB: Gen<B>,
        genC: Gen<C>,
        trials: Int = defaultTrials,
        seed: Long = defaultSeed,
        label: String = "property",
        check: (A, B, C) -> Unit
    ) = forAll(
        Gen(
            generate = { r, s -> Triple(genA.generate(r, s), genB.generate(r, s), genC.generate(r, s)) },
            shrink = { (a, b, c) ->
                genA.shrink(a).map { Triple(it, b, c) } +
                    genB.shrink(b).map { Triple(a, it, c) } +
                    genC.shrink(c).map { Triple(a, b, it) }
            }
        ),
        trials,
        seed,
        label
    ) { (a, b, c) -> check(a, b, c) }
}
