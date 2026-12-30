package dev.quantumfox.walkie.core

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Random

// What it takes to be somebody else in a group: a name that says nothing, and films that do not say when and on which phone they were made.

/**
 * Names for being incognito: an adjective and an animal, such as "Quiet Otter". Each adjective is said of anybody and of any of the animals without a second
 * meaning, and none is about how somebody looks, how old they are, where they are from or what they think. Nor is any of them somebody's own name, or sounds
 * like a joke about those of any people: so there is no "Running Deer".
 */
object MadeUpNames {
    internal val HOW = ("Azure Brave Breezy Bright Brisk Bubbly Calm Careful Chatty Cheerful Clever Cobalt Copper Coral Cosy Crimson Curious Daring Drifting Dreamy " +
        "Eager Early Emerald Friendly Gentle Gliding Golden Grateful Happy Helpful Hidden Honest Hopeful Humming Indigo Jolly Joyful Kind Lively Lucky Magic Marble " +
        "Mellow Merry Mighty Misty Modest Musical Nimble Noble Opal Patient Peaceful Pearly Playful Polite Proud Punctual Quick Quiet Rapid Reliable Resting " +
        "Sailing Sandy Secret Sensible Silent Sleepy Smiling Snowy Snug Sociable Solar Speedy Spotted Starry Steady " +
        "Striped Sunny Swift Swimming Teal Thoughtful Tidy Trusty Turquoise Velvet Waking Warm Whistling Wise Witty Woodland").split(" ")
    internal val WHO = ("Albatross Alpaca Antelope Badger Bat Bluebird Bumblebee Butterfly Camel Canary Caribou Chinchilla Chipmunk Cricket Curlew " +
        "Dolphin Dormouse Dragonfly Duck Egret Falcon Ferret Finch Firefly Flamingo Fox Frog Gazelle Gecko Giraffe Grasshopper Hamster Hare " +
        "Hedgehog Heron Hummingbird Ibex Ibis Jackdaw Jellyfish Kestrel Kingfisher Koala Ladybird Lark Lemur Leopard Llama Lobster Lynx Magpie " +
        "Marmot Marten Meerkat Moose Moth Newt Nightingale Octopus Osprey Otter Owl Panda Partridge Pelican Penguin Pheasant Platypus Puffin " +
        "Quail Rabbit Raccoon Raven Reindeer Salamander Salmon Sandpiper Seahorse Seal Skylark Sparrow Squirrel Starfish Starling Stork Swan Swordfish " +
        "Tern Thrush Tiger Tortoise Toucan Turtle Vole Walrus Wombat Wren Yak Zebra").split(" ")

    private val chance = SecureRandom()

    /** One of more than nine thousand, and never [but]: whoever asks for another gets another. */
    fun one(but: String = "", random: Random = chance): String {
        while (true) "${HOW[random.nextInt(HOW.size)]} ${WHO[random.nextInt(WHO.size)]}".let { if (it != but) return it }
    }
}

/**
 * The same film, without when it was made and by which version of Android, which the phone's own recorder writes into it. Nothing in it changes its place, so it
 * plays as before. What cannot be made sense of is left as it is.
 */
fun withoutDates(mp4: ByteArray): ByteArray = mp4.copyOf().also { film ->
    fun type(at: Int) = String(film, at + 4, 4, Charsets.ISO_8859_1)
    fun look(from: Int, to: Int) {
        var at = from
        while (at + HEAD <= to) {
            val said = ByteBuffer.wrap(film, at, 4).int.toLong() and 0xffffffffL
            val long = said == 1L && at + 2 * HEAD <= to
            val size = when { long -> ByteBuffer.wrap(film, at + HEAD, 8).long; said == 0L -> (to - at).toLong(); else -> said }
            val inside = at + if (long) 2 * HEAD else HEAD
            if (size < inside - at || size > to - at) return
            val end = at + size.toInt()
            when (type(at)) {
                "moov", "trak", "mdia" -> look(inside, end)
                // Made, and last changed. How long each is depends on the first byte.
                "mvhd", "tkhd", "mdhd" -> if (inside + 4 < end) film.fill(0, inside + 4, minOf(end, inside + 4 + if (film[inside] == 1.toByte()) 16 else 8))
                "udta", "meta", "uuid" -> { "free".toByteArray().copyInto(film, at + 4); film.fill(0, inside, end) }
            }
            at = end
        }
    }
    look(0, film.size)
}
private const val HEAD = 8
