package org.yapyap.gui.composer

/** The emoji picker's tabs, in display order. */
enum class EmojiCategory { SMILEYS, PEOPLE, ANIMALS, FOOD, ACTIVITIES, TRAVEL, OBJECTS, SYMBOLS }

/** One Unicode emoji with its `:shortcode:` (without colons) and extra search [keywords]. */
data class Emoji(val char: String, val shortcode: String, val category: EmojiCategory, val keywords: String = "")

/** Compact built-in emoji table: one `emoji shortcode [keywords]` line per entry, grouped by category. */
object EmojiData {
    val all: List<Emoji> by lazy {
        TABLE.flatMap { (category, lines) ->
            lines.trimIndent().lines().filter { it.isNotBlank() }.map { line ->
                val parts = line.trim().split(' ')
                Emoji(parts[0], parts[1], category, parts.drop(2).joinToString(" "))
            }
        }
    }

    fun inCategory(category: EmojiCategory): List<Emoji> = all.filter { it.category == category }

    /** Shortcode prefix matches first, then shortcode or keyword substring matches; at most [limit]. */
    fun search(query: String, limit: Int = Int.MAX_VALUE): List<Emoji> {
        val q = query.trim().lowercase().removePrefix(":").removeSuffix(":")
        if (q.isEmpty()) return all.take(limit)
        val (prefix, rest) = all.partition { it.shortcode.startsWith(q) }
        val contains = rest.filter { q in it.shortcode || q in it.keywords }
        return (prefix + contains).take(limit)
    }

    private val TABLE: List<Pair<EmojiCategory, String>> = listOf(
        EmojiCategory.SMILEYS to """
            😀 grinning happy
            😃 smiley happy
            😄 smile happy
            😁 grin
            😆 laughing satisfied
            😅 sweat_smile
            🤣 rofl lol
            😂 joy tears lol
            🙂 slight_smile
            🙃 upside_down
            😉 wink
            😊 blush
            😇 innocent angel
            🥰 smiling_face_with_hearts love
            😍 heart_eyes love
            🤩 star_struck
            😘 kissing_heart
            😗 kissing
            😚 kissing_closed_eyes
            😋 yum tasty
            😛 stuck_out_tongue
            😜 stuck_out_tongue_winking_eye
            🤪 zany
            😝 stuck_out_tongue_closed_eyes
            🤑 money_mouth
            🤗 hugs
            🤭 hand_over_mouth
            🤫 shushing
            🤔 thinking hmm
            🤐 zipper_mouth
            🤨 raised_eyebrow
            😐 neutral
            😑 expressionless
            😶 no_mouth
            😏 smirk
            😒 unamused
            🙄 roll_eyes
            😬 grimacing
            😮‍💨 exhale sigh
            🤥 lying
            😌 relieved
            😔 pensive
            😪 sleepy
            🤤 drooling
            😴 sleeping zzz
            😷 mask sick
            🤒 thermometer_face sick
            🤕 head_bandage
            🤢 nauseated
            🤮 vomiting
            🤧 sneezing
            🥵 hot_face
            🥶 cold_face
            🥴 woozy
            😵 dizzy_face
            🤯 exploding_head mind_blown
            🤠 cowboy
            🥳 partying party
            😎 sunglasses cool
            🤓 nerd
            🧐 monocle
            😕 confused
            😟 worried
            🙁 slight_frown
            ☹️ frowning
            😮 open_mouth surprised
            😯 hushed
            😲 astonished
            😳 flushed
            🥺 pleading
            😦 frowning_open_mouth
            😧 anguished
            😨 fearful
            😰 cold_sweat
            😥 sad_relieved
            😢 cry sad
            😭 sob crying
            😱 scream
            😖 confounded
            😣 persevere
            😞 disappointed
            😓 sweat
            😩 weary
            😫 tired_face
            🥱 yawning
            😤 triumph
            😡 rage angry
            😠 angry
            🤬 cursing
            😈 smiling_imp devil
            👿 imp
            💀 skull dead
            ☠️ skull_crossbones
            💩 poop
            🤡 clown
            👻 ghost
            👽 alien
            🤖 robot
            🙈 see_no_evil monkey
            🙉 hear_no_evil monkey
            🙊 speak_no_evil monkey
        """,
        EmojiCategory.PEOPLE to """
            👋 wave hello
            🤚 raised_back_of_hand
            🖐️ raised_hand_with_fingers_splayed
            ✋ raised_hand stop
            🖖 vulcan
            👌 ok_hand
            🤌 pinched_fingers
            ✌️ v victory peace
            🤞 crossed_fingers luck
            🤟 love_you_gesture
            🤘 metal rock
            🤙 call_me
            👈 point_left
            👉 point_right
            👆 point_up_2
            👇 point_down
            ☝️ point_up
            👍 thumbsup +1 like yes
            👎 thumbsdown -1 dislike no
            ✊ fist
            👊 punch
            🤛 fist_left
            🤜 fist_right
            👏 clap applause
            🙌 raised_hands
            👐 open_hands
            🤲 palms_up
            🤝 handshake deal
            🙏 pray please thanks
            ✍️ writing_hand
            💅 nail_care
            🤳 selfie
            💪 muscle strong
            👀 eyes look
            👁️ eye
            👅 tongue
            👄 lips
            👶 baby
            🧒 child
            👦 boy
            👧 girl
            🧑 person
            👨 man
            👩 woman
            🧓 older_adult
            👴 older_man
            👵 older_woman
            🤦 facepalm
            🤷 shrug
            🙋 raising_hand
            🙇 bow
            💁 information_desk_person
            🙅 no_good
            🙆 ok_person
            💃 dancer
            🕺 man_dancing
            🚶 walking
            🏃 running
            🧠 brain
            🫀 anatomical_heart
            🦷 tooth
            🦴 bone
            👣 footprints
        """,
        EmojiCategory.ANIMALS to """
            🐶 dog
            🐱 cat
            🐭 mouse
            🐹 hamster
            🐰 rabbit
            🦊 fox
            🐻 bear
            🐼 panda
            🐨 koala
            🐯 tiger
            🦁 lion
            🐮 cow
            🐷 pig
            🐸 frog
            🐵 monkey_face
            🐒 monkey
            🐔 chicken
            🐧 penguin
            🐦 bird
            🐤 baby_chick
            🦆 duck
            🦅 eagle
            🦉 owl
            🦇 bat
            🐺 wolf
            🐗 boar
            🐴 horse
            🦄 unicorn
            🐝 bee
            🐛 bug caterpillar
            🦋 butterfly
            🐌 snail
            🐞 lady_beetle
            🐜 ant
            🕷️ spider
            🐢 turtle
            🐍 snake
            🦎 lizard
            🐙 octopus
            🦑 squid
            🦀 crab
            🐠 tropical_fish
            🐟 fish
            🐬 dolphin
            🐳 whale
            🦈 shark
            🐊 crocodile
            🐘 elephant
            🦒 giraffe
            🐪 camel
            🐑 sheep
            🐐 goat
            🌵 cactus
            🎄 christmas_tree
            🌲 evergreen_tree
            🌳 deciduous_tree
            🌴 palm_tree
            🌱 seedling
            🌿 herb
            🍀 four_leaf_clover luck
            🍁 maple_leaf
            🍂 fallen_leaf
            🌸 cherry_blossom
            🌹 rose
            🌻 sunflower
            🌼 blossom
            🌷 tulip
            🍄 mushroom
        """,
        EmojiCategory.FOOD to """
            🍏 green_apple
            🍎 apple
            🍐 pear
            🍊 tangerine orange
            🍋 lemon
            🍌 banana
            🍉 watermelon
            🍇 grapes
            🍓 strawberry
            🫐 blueberries
            🍒 cherries
            🍑 peach
            🥭 mango
            🍍 pineapple
            🥥 coconut
            🥝 kiwi
            🍅 tomato
            🍆 eggplant
            🥑 avocado
            🥦 broccoli
            🥕 carrot
            🌽 corn
            🌶️ hot_pepper
            🥔 potato
            🍞 bread
            🥐 croissant
            🥖 baguette
            🧀 cheese
            🥚 egg
            🍳 fried_egg cooking
            🥞 pancakes
            🥓 bacon
            🥩 steak
            🍗 poultry_leg chicken
            🍖 meat_on_bone
            🌭 hotdog
            🍔 hamburger burger
            🍟 fries
            🍕 pizza
            🥪 sandwich
            🌮 taco
            🌯 burrito
            🥗 salad
            🍝 spaghetti pasta
            🍜 ramen noodles
            🍣 sushi
            🍤 fried_shrimp
            🍙 rice_ball
            🍚 rice
            🍦 icecream
            🍩 doughnut donut
            🍪 cookie
            🎂 birthday cake
            🍰 cake
            🧁 cupcake
            🍫 chocolate_bar
            🍬 candy
            🍭 lollipop
            🍿 popcorn
            ☕ coffee
            🍵 tea
            🥛 milk
            🍺 beer
            🍻 beers cheers
            🥂 clinking_glasses champagne
            🍷 wine_glass
            🍸 cocktail
            🍹 tropical_drink
            🥤 cup_with_straw
        """,
        EmojiCategory.ACTIVITIES to """
            ⚽ soccer football
            🏀 basketball
            🏈 american_football
            ⚾ baseball
            🎾 tennis
            🏐 volleyball
            🏉 rugby
            🎱 8ball billiards
            🏓 ping_pong
            🏸 badminton
            🥊 boxing_glove
            🥋 martial_arts
            ⛳ golf
            🏹 bow_and_arrow
            🎣 fishing_pole
            🎿 ski
            🏂 snowboarder
            🏆 trophy winner
            🥇 first_place_medal gold
            🥈 second_place_medal silver
            🥉 third_place_medal bronze
            🏅 medal
            🎖️ military_medal
            🎫 ticket
            🎭 performing_arts theater
            🎨 art palette
            🎬 clapper movie
            🎤 microphone karaoke
            🎧 headphones
            🎼 musical_score
            🎹 musical_keyboard piano
            🥁 drum
            🎷 saxophone
            🎸 guitar
            🎺 trumpet
            🎻 violin
            🎲 game_die dice
            🎯 dart bullseye
            🎳 bowling
            🎮 video_game gaming
            🧩 puzzle_piece
            ♟️ chess_pawn
            🎉 tada party celebration
            🎊 confetti_ball
            🎈 balloon
            🎁 gift present
            🎀 ribbon
        """,
        EmojiCategory.TRAVEL to """
            🚗 car
            🚕 taxi
            🚌 bus
            🚎 trolleybus
            🏎️ racing_car
            🚓 police_car
            🚑 ambulance
            🚒 fire_engine
            🚚 truck
            🚜 tractor
            🚲 bike bicycle
            🛵 motor_scooter
            🏍️ motorcycle
            🚂 steam_locomotive
            🚆 train
            🚀 rocket
            🛸 flying_saucer ufo
            ✈️ airplane plane
            🚁 helicopter
            ⛵ sailboat
            🚤 speedboat
            🚢 ship
            ⚓ anchor
            🏠 house home
            🏢 office
            🏥 hospital
            🏫 school
            🏰 castle
            🗼 tokyo_tower
            🗽 statue_of_liberty
            ⛰️ mountain
            🌋 volcano
            🏖️ beach
            🏝️ desert_island
            🌍 earth_africa globe
            🌎 earth_americas
            🌏 earth_asia
            🌙 crescent_moon moon
            🌞 sun_with_face
            ☀️ sunny sun
            ⭐ star
            🌟 star2 glowing_star
            ☁️ cloud
            ⛅ partly_sunny
            🌧️ rain
            ⛈️ thunder_cloud_and_rain
            ❄️ snowflake
            ⛄ snowman
            🔥 fire
            💧 droplet
            🌊 ocean wave
            🌈 rainbow
            ⚡ zap lightning
        """,
        EmojiCategory.OBJECTS to """
            ⌚ watch
            📱 iphone phone
            💻 computer laptop
            ⌨️ keyboard
            🖥️ desktop
            🖨️ printer
            🖱️ mouse_three_button
            💾 floppy_disk save
            💿 cd
            📷 camera
            📹 video_camera
            📺 tv
            📻 radio
            🔋 battery
            🔌 electric_plug
            💡 bulb idea
            🔦 flashlight
            🕯️ candle
            💰 moneybag
            💵 dollar
            💳 credit_card
            💎 gem diamond
            🔧 wrench
            🔨 hammer
            🛠️ tools
            ⚙️ gear
            🔩 nut_and_bolt
            🧲 magnet
            💣 bomb
            🔪 knife
            🛡️ shield
            🔮 crystal_ball
            🧪 test_tube
            🔬 microscope
            🔭 telescope
            💊 pill
            💉 syringe
            🔑 key
            🔒 lock
            🔓 unlock
            🚪 door
            🛏️ bed
            🧹 broom
            🧺 basket
            📦 package box
            📫 mailbox
            📝 memo note
            📁 file_folder
            📅 date calendar
            📈 chart_with_upwards_trend
            📉 chart_with_downwards_trend
            📌 pushpin
            📎 paperclip
            📏 straight_ruler
            ✂️ scissors
            📖 book open_book
            📚 books
            🔖 bookmark
            🔍 mag search
            🔔 bell
            🔕 no_bell
            📢 loudspeaker
            📣 mega
            ⏰ alarm_clock
            ⏳ hourglass
            📡 satellite_antenna
        """,
        EmojiCategory.SYMBOLS to """
            ❤️ heart love red_heart
            🧡 orange_heart
            💛 yellow_heart
            💚 green_heart
            💙 blue_heart
            💜 purple_heart
            🖤 black_heart
            🤍 white_heart
            🤎 brown_heart
            💔 broken_heart
            ❣️ heart_exclamation
            💕 two_hearts
            💞 revolving_hearts
            💓 heartbeat
            💗 heartpulse
            💖 sparkling_heart
            💘 cupid
            💝 gift_heart
            💯 100 hundred
            💢 anger
            💥 boom collision
            💫 dizzy
            💦 sweat_drops
            💨 dash
            💤 zzz sleep
            ✨ sparkles
            ✅ white_check_mark check
            ✔️ heavy_check_mark
            ❌ x cross
            ❎ negative_squared_cross_mark
            ❓ question
            ❗ exclamation
            ‼️ bangbang
            ⚠️ warning
            🚫 no_entry_sign prohibited
            ⛔ no_entry
            🔞 underage
            ♻️ recycle
            ➕ heavy_plus_sign
            ➖ heavy_minus_sign
            ➡️ arrow_right
            ⬅️ arrow_left
            ⬆️ arrow_up
            ⬇️ arrow_down
            🔄 arrows_counterclockwise refresh
            🔙 back
            🔝 top
            ⭕ o
            🔴 red_circle
            🟠 orange_circle
            🟡 yellow_circle
            🟢 green_circle
            🔵 large_blue_circle
            🟣 purple_circle
            ⚫ black_circle
            ⚪ white_circle
            🔶 large_orange_diamond
            🔷 large_blue_diamond
            ©️ copyright
            ®️ registered
            ™️ tm trademark
            #️⃣ hash
            ℹ️ information_source
            🆗 ok
            🆕 new
            🆒 cool_button
            🆓 free
            ▶️ arrow_forward play
            ⏸️ pause
            ⏹️ stop
        """,
    )
}
