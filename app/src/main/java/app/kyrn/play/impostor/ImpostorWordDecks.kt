package app.kyrn.play.impostor

import java.security.SecureRandom

data class ImpostorDeck(
    val id: String,
    val label: String,
    val words: List<String>
)

object ImpostorWordDecks {
    const val RANDOM_DECK_ID = "random"

    private val decks: List<ImpostorDeck> = listOf(
        ImpostorDeck(
            id = "everyday",
            label = "Everyday",
            words = listOf(
                "Umbrella", "Toaster", "Bookmark", "Flashlight", "Scissors",
                "Stapler", "Pillow", "Backpack", "Keychain", "Notebook",
                "Compass", "Candle", "Whistle", "Mirror", "Doorbell",
                "Toothbrush", "Ladder", "Padlock", "Lantern", "Blanket",
                "Teapot", "Wallet", "Hanger", "Pencil", "Alarm", "Calendar"
            )
        ),
        ImpostorDeck(
            id = "food",
            label = "Food",
            words = listOf(
                "Pancake", "Sushi", "Popcorn", "Pretzel", "Waffle",
                "Avocado", "Taco", "Ramen", "Croissant", "Lasagna",
                "Bagel", "Dumpling", "Gelato", "Burrito", "Omelette",
                "Pizza", "Hummus", "Churro", "Espresso", "Mango",
                "Cinnamon", "Granola", "Donut", "Salsa", "Falafel", "Brownie"
            )
        ),
        ImpostorDeck(
            id = "places",
            label = "Places",
            words = listOf(
                "Lighthouse", "Library", "Greenhouse", "Bakery", "Museum",
                "Harbor", "Stadium", "Subway", "Observatory", "Volcano",
                "Waterfall", "Campsite", "Airport", "Carnival", "Aquarium",
                "Theater", "Canyon", "Island", "Market", "Bridge",
                "Castle", "Desert", "Meadow", "Boardwalk", "Pharmacy", "Garage"
            )
        ),
        ImpostorDeck(
            id = "animals",
            label = "Animals",
            words = listOf(
                "Penguin", "Octopus", "Flamingo", "Chameleon", "Hedgehog",
                "Dolphin", "Raccoon", "Giraffe", "Owl", "Koala",
                "Narwhal", "Cheetah", "Otter", "Peacock", "Kangaroo",
                "Squirrel", "Toucan", "Turtle", "Badger", "Lynx",
                "Seahorse", "Panda", "Falcon", "Llama", "Walrus", "Firefly"
            )
        ),
        ImpostorDeck(
            id = "travel",
            label = "Travel",
            words = listOf(
                "Passport", "Suitcase", "Boarding pass", "Hammock", "Gondola",
                "Postcard", "Cruise", "Binoculars", "Road trip", "Hostel",
                "Ferry", "Taxi", "Glacier", "Souvenir", "Jet lag",
                "Carry-on", "Map", "Cabin", "Passport stamp", "Train",
                "Tram", "Safari", "Beach towel", "Campfire", "Sunscreen", "Hotel"
            )
        ),
        ImpostorDeck(
            id = "movies_tv",
            label = "Movies & TV",
            words = listOf(
                "Plot twist", "Trailer", "Director", "Cliffhanger", "Soundtrack",
                "Stunt double", "Popcorn", "Sitcom", "Premiere", "Credits",
                "Villain", "Sequel", "Cameo", "Bloopers", "Subtitle",
                "Documentary", "Animation", "Pilot episode", "Flashback", "Oscar",
                "Cast", "Screenplay", "Prop", "Green screen", "Marathon", "Reboot"
            )
        ),
        ImpostorDeck(
            id = "sports",
            label = "Sports",
            words = listOf(
                "Goalkeeper", "Marathon", "Overtime", "Penalty", "Surfboard",
                "Trophy", "Halftime", "Skateboard", "Racket", "Snowboard",
                "Kayak", "Whistle", "Archery", "Billiard", "Bowling",
                "Volleyball", "Badminton", "Relay", "Sprint", "Helmet",
                "Referee", "Scoreboard", "Bleachers", "Warmup", "Jersey", "Medal"
            )
        ),
        ImpostorDeck(
            id = "tech",
            label = "Tech",
            words = listOf(
                "Keyboard", "Satellite", "Firewall", "Bluetooth", "Battery",
                "Headphones", "Router", "Podcast", "Microchip", "Drone",
                "QR code", "Charger", "Joystick", "Camera", "Tablet",
                "Backup", "Password", "Emoji", "Browser", "Pixel",
                "Sensor", "Antenna", "Speaker", "Terminal", "Adapter", "Widget"
            )
        )
    )

    private val decksById: Map<String, ImpostorDeck> = decks.associateBy { it.id }

    fun allDecks(): List<ImpostorDeck> = decks

    fun deckById(id: String?): ImpostorDeck? {
        if (id.isNullOrEmpty()) return null
        return decksById[id.trim().lowercase()]
    }

    fun isConcreteDeckId(id: String?): Boolean = deckById(id) != null

    fun wordAt(deckId: String?, index: Int): String? {
        val deck = deckById(deckId) ?: return null
        if (index !in deck.words.indices) return null
        return deck.words[index]
    }

    fun resolveDeckId(requestedId: String?, random: SecureRandom = SecureRandom()): String {
        val existing = deckById(requestedId)
        if (existing != null) return existing.id
        return decks[random.nextInt(decks.size)].id
    }
}
