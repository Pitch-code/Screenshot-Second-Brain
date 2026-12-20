package com.shelfie.core.classify

import com.shelfie.core.model.ScreenshotCategory

/** A weighted, deterministic piece of category evidence. */
internal data class Signal(
    val pattern: Regex,
    val weight: Double,
) {
    fun score(text: String): Double = if (pattern.containsMatchIn(text)) weight else 0.0
}

/** Text and entities evaluated together so broad tokens cannot decide alone. */
internal data class SignalContext(
    val text: String,
    val entities: ExtractedEntities,
)

/**
 * Positive evidence, explicit negative evidence, and a contextual admission gate.
 *
 * A gate answers whether the screenshot has the kind of context the category
 * requires. Negative signals then resolve known collisions inside admitted text.
 */
internal data class CategoryEvidence(
    val positive: List<Signal>,
    val negative: List<Signal> = emptyList(),
    val gate: (SignalContext) -> Boolean = { true },
) {
    fun score(context: SignalContext): Double {
        if (!gate(context)) return 0.0
        val positiveScore = positive.sumOf { it.score(context.text) }
        val negativeScore = negative.sumOf { it.score(context.text) }
        return (positiveScore - negativeScore).coerceAtLeast(0.0)
    }
}

private fun phrases(vararg terms: String, weight: Double): List<Signal> =
    terms.map { term ->
        val escaped = term.trim()
            .split(Regex("""\s+"""))
            .joinToString("""\s+""") { Regex.escape(it) }
        // Letters, numbers, and combining marks are token characters. Java's \b
        // is inconsistent around the combining marks used by Indic scripts.
        Signal(
            Regex(
                """(?<![\p{L}\p{M}\p{N}])$escaped(?![\p{L}\p{M}\p{N}])""",
                RegexOption.IGNORE_CASE,
            ),
            weight,
        )
    }

private fun patterns(vararg regexes: String, weight: Double): List<Signal> =
    regexes.map { Signal(Regex(it, RegexOption.IGNORE_CASE), weight) }

private fun regex(pattern: String): Regex = Regex(pattern, RegexOption.IGNORE_CASE)

private val PAYMENT_COMPLETION = regex(
    """\b(?:payment|transaction|transfer)\s+(?:was\s+)?(?:successful|completed|received)\b|""" +
        """\b(?:paid\s+to|amount\s+paid|money\s+sent|payment\s+received)\b|""" +
        """(?:भुगतान|पेमेंट|भरणा)\s+(?:सफल|यशस्वी)|""" +
        """\bpayment\s+ho\s+gaya\b""",
)
private val PAYMENT_REFERENCE_CONTEXT = regex(
    """\b(?:UPI\s*(?:Ref(?:erence)?|Txn|Transaction)(?:\s*(?:No\.?|ID))?|UTR(?:\s*No\.?)?)\b""",
)
private val DEBIT_OR_CREDIT = regex("""\b(?:debited|credited)\b""")
private val PAYMENT_RAIL = regex("""\b(?:UPI|IMPS|NEFT|RTGS|BHIM)\b""")
private val PRODUCT_OR_MENU_CONTEXT = regex(
    """\b(?:add\s+to\s+(?:cart|bag)|buy\s+now|mrp|menu|per\s+plate|wishlist|sold\s+by)\b""",
)

private val NETWORK_CONTEXT = regex(
    """\b(?:wi[\s-]?fi|ssid|network\s+(?:name|key)|hotspot|wpa[23]?)\b""",
)
private val CREDENTIAL_CONTEXT = regex(
    """\b(?:password|passphrase|network\s+key|wi[\s-]?fi\s+(?:key|password)|wpa[23]?)\b""",
)
private val PASSWORD_RESET_CONTEXT = regex(
    """\b(?:reset|forgot|change|new)\s+(?:your\s+)?(?:wi[\s-]?fi\s+|network\s+)?password\b|""" +
        """\bhow\s+to\s+(?:reset|change)\b""",
)

private val MESSAGING_PLATFORM = regex(
    """\b(?:whatsapp|telegram|instagram|messenger|snapchat)\b""",
)
private val CHAT_UI_CONTEXT = regex(
    """\b(?:typing|online|last\s+seen|forwarded|replied\s+to|reacted\s+to|voice\s+message|seen)\b|""" +
        """\b(?:this|you)\s+(?:message\s+was|deleted\s+this\s+message)\b""",
)
private val STRONG_CHAT_CONTEXT = regex(
    """\b(?:this\s+message\s+was\s+deleted|you\s+deleted\s+this\s+message|""" +
        """voice\s+message|replied\s+to|reacted\s+to)\b""",
)

private val TICKET_OBJECT = regex(
    """\b(?:e-ticket|boarding\s+pass|train\s+ticket|flight\s+ticket|bus\s+ticket|movie\s+ticket)\b|""" +
        """(?:ट्रेन|फ्लाइट|बस)\s+टिकट|(?:रेल्वे|बस|चित्रपटाचे)\s+तिकीट|""" +
        """\btrain\s+ticket\s+confirm(?:ed)?\b""",
)
private val TRANSPORT_OR_EVENT = regex(
    """\b(?:train|flight|airline|bus|movie|cinema|showtime|irctc|indigo|air\s+india|spicejet|redbus|bookmyshow|pvr|inox)\b|""" +
        """(?:ट्रेन|फ्लाइट|बस|चित्रपट)""",
)
private val TICKET_LOGISTICS = regex(
    """\b(?:seat|coach|platform|gate|departure|arrival|boarding|showtime|screen|passenger|journey)\b""",
)
private val BOOKING_CONFIRMED = regex("""\bbooking\s+confirmed\b|\bconfirmed\s+booking\b""")
private val SUPPORT_TICKET = regex(
    """\b(?:support|helpdesk|complaint|issue)\s+(?:ticket|reference)|""" +
        """\bticket\s+(?:raised|opened|resolved)\b""",
)

private val SHOPPING_INTENT = regex(
    """\b(?:add\s+to\s+(?:cart|bag|wishlist|wish\s+list)|buy\s+now|place\s+order|proceed\s+to\s+buy)\b|""" +
        """(?:अभी\s+खरीदें|कार्ट\s+में\s+जोड़ें|खरेदी\s+करा|कार्टमध्ये\s+जोडा)|""" +
        """\b(?:abhi\s+kharido|cart\s+mein\s+add)\b""",
)
private val PRODUCT_LISTING_CONTEXT = regex(
    """\b(?:sold\s+by|deliver\s+to|free\s+delivery|cash\s+on\s+delivery|no\s+cost\s+emi|""" +
        """in\s+stock|out\s+of\s+stock|inclusive\s+of\s+all\s+taxes|m\.?r\.?p\.?)\b""",
)
private val MARKETPLACE = regex(
    """\b(?:amazon|flipkart|myntra|meesho|ajio|nykaa|blinkit|zepto|bigbasket|snapdeal|""" +
        """tata\s+cliq|jiomart|firstcry|croma)\b""",
)
private val DISCOUNT_CONTEXT = regex("""\b(?:offer\s+price|discount|coupon|you\s+save)\b|\b[0-9]+\s*%\s*off\b""")

private val CONTACT_CONTEXT = regex(
    """\b(?:save\s+contact|add\s+to\s+contacts?|contact\s+details|call\s+now|mobile\s+no\.?|phone\s+number)\b""",
)
private val NON_CONTACT_NUMBER_CONTEXT = regex(
    """\b(?:order|account|customer|reference|tracking|invoice|support\s+ticket)\s*(?:no\.?|number|id)?\b""",
)

private val EXPLICIT_DOCUMENT = regex(
    """\b(?:certificate|agreement|insurance\s+policy|policy\s+number|offer\s+letter)\b""",
)
private val DOCUMENT_DETAIL = regex(
    """\b(?:expiry\s+date|registration\s+no\.?|enrolment|policy\s+holder|insured\s+person)\b""",
)

private val GOVERNMENT_DOCUMENT = regex(
    """\b(?:aadhaar|aadhar|pan\s+card|permanent\s+account\s+number|voter\s+id|epic\s+no\.?|""" +
        """passport\s+(?:no\.?|number)|driving\s+licen[cs]e|ration\s+card|food\s+security\s+card)\b""",
)
private val GOVERNMENT_AUTHORITY = regex(
    """\b(?:government\s+of\s+india|govt\.?\s+of\s+india|unique\s+identification\s+authority|uidai|""" +
        """election\s+commission\s+of\s+india|income\s+tax\s+department|""" +
        """ministry\s+of\s+road\s+transport|union\s+of\s+india)\b""",
)
private val GOVERNMENT_ID_DETAIL = regex(
    """\b(?:date\s+of\s+birth|valid\s+(?:till|until)|issued\s+on|elector|dl\s+no\.?|epic\s+no\.?)\b""",
)

/**
 * Category evidence table. Signals stay deliberately coarse; admission gates do
 * the precision work by requiring context instead of ever-growing keyword lists.
 */
internal object CategorySignals {

    val table: Map<ScreenshotCategory, CategoryEvidence> = mapOf(
        ScreenshotCategory.PAYMENTS to CategoryEvidence(
            positive = buildList {
                addAll(
                    phrases(
                        "payment successful",
                        "transaction successful",
                        "transfer successful",
                        "paid to",
                        "amount paid",
                        "money sent",
                        "payment received",
                        "भुगतान सफल",
                        "पेमेंट सफल",
                        "पेमेंट यशस्वी",
                        "भरणा यशस्वी",
                        "payment ho gaya",
                        weight = 4.0,
                    ),
                )
                addAll(phrases("debited", "credited", weight = 3.0))
                addAll(patterns(PAYMENT_REFERENCE_CONTEXT.pattern, weight = 3.5))
                addAll(phrases("upi", "imps", "neft", "rtgs", "bhim", weight = 2.0))
                addAll(phrases("paytm", "phonepe", "google pay", "gpay", "amazon pay", weight = 1.5))
                addAll(patterns("""(?:₹|rs\.?|inr|\$|€|£|¥|₩|₽|฿)\s?[0-9]""", weight = 1.0))
            },
            negative = buildList {
                addAll(patterns(PRODUCT_OR_MENU_CONTEXT.pattern, weight = 4.0))
                addAll(phrases("payment due", "pay now", weight = 3.0))
            },
            gate = { context ->
                PAYMENT_COMPLETION.containsMatchIn(context.text) ||
                    PAYMENT_REFERENCE_CONTEXT.containsMatchIn(context.text) ||
                    (DEBIT_OR_CREDIT.containsMatchIn(context.text) && context.entities.amounts.isNotEmpty()) ||
                    (PAYMENT_RAIL.containsMatchIn(context.text) &&
                        regex("""\b(?:paid|sent|received|successful|completed)\b""")
                            .containsMatchIn(context.text))
            },
        ),

        ScreenshotCategory.OTP_CODES to CategoryEvidence(
            positive = buildList {
                addAll(
                    phrases(
                        "otp",
                        "one time password",
                        "one-time password",
                        "verification code",
                        "security code",
                        "authentication code",
                        "passcode",
                        "ओटीपी",
                        "सत्यापन कोड",
                        "पडताळणी कोड",
                        weight = 4.0,
                    ),
                )
                addAll(phrases("do not share", "never share", "valid for", "expires in", weight = 1.0))
                addAll(patterns("""\b[0-9]{4,8}\b\s*is\s+(?:your|the)""", weight = 2.5))
                addAll(patterns("""\b[O0]TP\b""", weight = 3.5))
            },
            gate = { context -> context.entities.otpCodes.isNotEmpty() },
        ),

        ScreenshotCategory.TICKETS to CategoryEvidence(
            positive = buildList {
                addAll(phrases("pnr", "e-ticket", "boarding pass", "train ticket", "flight ticket", "bus ticket", "movie ticket", weight = 4.0))
                addAll(phrases("booking confirmed", "seat no", "coach", "platform", "gate", "departure", "showtime", weight = 2.5))
                addAll(phrases("irctc", "indigo", "air india", "spicejet", "redbus", "bookmyshow", "pvr", "inox", weight = 2.0))
                addAll(phrases("train", "flight", "bus", "movie", "passenger", "journey", "ticket", weight = 1.5))
                addAll(phrases("ट्रेन टिकट", "फ्लाइट टिकट", "बस टिकट", "रेल्वे तिकीट", "चित्रपटाचे तिकीट", "train ticket confirm", weight = 4.0))
            },
            negative = buildList {
                addAll(patterns(SUPPORT_TICKET.pattern, weight = 6.0))
                addAll(phrases("order number", "tracking number", weight = 3.0))
            },
            gate = { context ->
                context.entities.pnrCodes.isNotEmpty() ||
                    TICKET_OBJECT.containsMatchIn(context.text) ||
                    (TRANSPORT_OR_EVENT.containsMatchIn(context.text) &&
                        (TICKET_LOGISTICS.containsMatchIn(context.text) ||
                            BOOKING_CONFIRMED.containsMatchIn(context.text)))
            },
        ),

        ScreenshotCategory.WIFI_PASSWORDS to CategoryEvidence(
            positive = buildList {
                addAll(phrases("wifi password", "wi-fi password", "network key", "wifi key", "wi-fi key", "passphrase", weight = 4.0))
                addAll(phrases("ssid", "network name", "wpa2", "wpa3", weight = 3.0))
                addAll(phrases("wifi", "wi-fi", "hotspot", "connect to network", weight = 1.5))
                addAll(patterns("""\bpass(?:word|phrase)\s*[:\-]""", weight = 1.0))
            },
            negative = buildList {
                addAll(phrases("reset password", "forgot password", "account password", "login password", "new password", weight = 5.0))
                addAll(patterns(PASSWORD_RESET_CONTEXT.pattern, weight = 6.0))
            },
            gate = { context ->
                NETWORK_CONTEXT.containsMatchIn(context.text) &&
                    CREDENTIAL_CONTEXT.containsMatchIn(context.text)
            },
        ),

        ScreenshotCategory.PRODUCTS to CategoryEvidence(
            positive = buildList {
                addAll(
                    phrases(
                        "add to cart",
                        "buy now",
                        "add to bag",
                        "add to wishlist",
                        "add to wish list",
                        "place order",
                        "proceed to buy",
                        "अभी खरीदें",
                        "कार्ट में जोड़ें",
                        "खरेदी करा",
                        "कार्टमध्ये जोडा",
                        "abhi kharido",
                        "cart mein add",
                        weight = 4.0,
                    ),
                )
                addAll(phrases("sold by", "deliver to", "free delivery", "cash on delivery", "no cost emi", "in stock", "out of stock", "inclusive of all taxes", weight = 3.0))
                addAll(phrases("amazon", "flipkart", "myntra", "meesho", "ajio", "nykaa", "blinkit", "zepto", "bigbasket", "snapdeal", "tata cliq", "jiomart", "firstcry", "croma", weight = 2.0))
                addAll(phrases("offer price", "mrp", "m.r.p", "discount", "ratings", "reviews", "wishlist", "coupon", "you save", "bestseller", "quantity", weight = 1.5))
                addAll(patterns("""\b[0-9]+\s*%\s*off\b""", weight = 1.5))
                addAll(patterns("""(?:₹|rs\.?|inr|\$|€|£|¥|₩|₽|฿)\s?[0-9]""", weight = 1.0))
            },
            negative = buildList {
                addAll(patterns(PAYMENT_COMPLETION.pattern, weight = 5.0))
                addAll(phrases("amount paid", "debited", "credited", weight = 4.0))
            },
            gate = { context ->
                SHOPPING_INTENT.containsMatchIn(context.text) ||
                    PRODUCT_LISTING_CONTEXT.containsMatchIn(context.text) ||
                    (MARKETPLACE.containsMatchIn(context.text) &&
                        DISCOUNT_CONTEXT.containsMatchIn(context.text))
            },
        ),

        ScreenshotCategory.CHATS to CategoryEvidence(
            positive = buildList {
                addAll(phrases("typing", "online", "last seen", "you deleted this message", "this message was deleted", "forwarded", weight = 3.0))
                addAll(phrases("whatsapp", "telegram", "instagram", "messenger", "snapchat", weight = 2.0))
                addAll(phrases("replied to", "reacted to", "voice message", "seen", weight = 1.5))
            },
            gate = { context ->
                (MESSAGING_PLATFORM.containsMatchIn(context.text) &&
                    CHAT_UI_CONTEXT.containsMatchIn(context.text)) ||
                    STRONG_CHAT_CONTEXT.containsMatchIn(context.text)
            },
        ),

        ScreenshotCategory.GOVERNMENT_IDS to CategoryEvidence(
            positive = buildList {
                addAll(phrases("aadhaar", "aadhar", "pan card", "permanent account number", "voter id", "epic no", "passport no", "passport number", "driving licence", "driving license", "ration card", "food security card", weight = 4.0))
                addAll(phrases("government of india", "govt. of india", "unique identification authority", "uidai", "election commission of india", "income tax department", "ministry of road transport", "union of india", weight = 2.5))
                addAll(phrases("date of birth", "valid till", "valid until", "issued on", "elector", "dl no", weight = 1.5))
            },
            negative = buildList {
                addAll(phrases("application status", "apply online", "how to update", "update service", "appointment booking", weight = 5.0))
            },
            gate = { context ->
                GOVERNMENT_DOCUMENT.containsMatchIn(context.text) ||
                    (GOVERNMENT_AUTHORITY.containsMatchIn(context.text) &&
                        GOVERNMENT_ID_DETAIL.containsMatchIn(context.text))
            },
        ),

        ScreenshotCategory.TRAVEL to CategoryEvidence(
            positive = buildList {
                addAll(phrases("hotel booking", "room booking", "check-in date", "check-out date", "travel itinerary", "holiday package", "tour package", "trip to", "nights stay", weight = 3.0))
                addAll(phrases("airbnb", "oyo", "booking.com", "agoda", "trivago", "goibibo", "treebo", "fabhotels", "hotels.com", weight = 2.0))
                addAll(phrases("hotel", "resort", "homestay", "guest house", "destination", "sightseeing", "itinerary", weight = 1.5))
            },
        ),

        ScreenshotCategory.HEALTH to CategoryEvidence(
            positive = buildList {
                addAll(phrases("steps today", "calories burned", "heart rate", "blood pressure", "blood sugar", "prescription", "body mass index", "blood test", "medical report", "workout", weight = 3.0))
                addAll(phrases("google fit", "samsung health", "fitbit", "cult.fit", "healthifyme", "strava", "kcal", "reps", "bpm", weight = 2.0))
                addAll(phrases("exercise", "fitness", "diet", "steps", "calories", "pulse", weight = 1.5))
                addAll(patterns("""\b[0-9]+\s?mg\b""", weight = 1.5))
            },
        ),

        ScreenshotCategory.BOOKS to CategoryEvidence(
            positive = buildList {
                addAll(phrases("goodreads", "kindle", "audible", "isbn", "paperback", "hardcover", "ebook", "want to read", "currently reading", "reading list", weight = 3.0))
                addAll(phrases("novel", "author", "book review", "chapters", "bookmark", weight = 2.0))
                addAll(phrases("reading", "literature", "fiction", "non-fiction", weight = 1.5))
            },
        ),

        ScreenshotCategory.LINKS_ARTICLES to CategoryEvidence(
            positive = buildList {
                addAll(phrases("min read", "upvotes", "downvotes", "read more", "continue reading", "share article", "posted by", weight = 3.0))
                addAll(phrases("reddit", "subreddit", "quora", "wikipedia", "hacker news", weight = 2.0))
                addAll(patterns("""\br/[a-z0-9_]{2,}""", """\bu/[a-z0-9_]{2,}""", weight = 2.5))
                addAll(phrases("article", "blog post", "comments", "opinion", "published on", weight = 1.5))
            },
        ),

        ScreenshotCategory.DOCUMENTS to CategoryEvidence(
            positive = buildList {
                addAll(phrases("certificate", "agreement", "policy number", "insurance policy", "offer letter", weight = 4.0))
                addAll(phrases("expiry date", "registration no", "enrolment", "policy holder", "insured person", weight = 1.5))
                addAll(phrases("insurance", "policy", "document", weight = 1.0))
            },
            negative = buildList {
                addAll(patterns(SUPPORT_TICKET.pattern, weight = 4.0))
                addAll(phrases("order reference", "payment reference", "booking reference", weight = 4.0))
            },
            gate = { context ->
                EXPLICIT_DOCUMENT.containsMatchIn(context.text) ||
                    (regex("""\b(?:insurance|policy)\b""").containsMatchIn(context.text) &&
                        DOCUMENT_DETAIL.containsMatchIn(context.text))
            },
        ),

        ScreenshotCategory.RECIPES to CategoryEvidence(
            positive = buildList {
                addAll(phrases("ingredients", "preheat", "serves", "prep time", "cook time", "recipe", weight = 3.0))
                addAll(patterns("""\b[0-9½¼¾]+\s?(?:cups?|tbsp|tsp|tablespoons?|teaspoons?|grams?|kg|ml|litres?)\b""", weight = 2.5))
                addAll(phrases("saute", "simmer", "garnish", "marinate", "knead", "whisk", "bake", weight = 1.5))
            },
        ),

        ScreenshotCategory.PLACES to CategoryEvidence(
            positive = buildList {
                addAll(phrases("directions", "eta", "km away", "nearby", "open now", "closed now", "get directions", weight = 3.0))
                addAll(phrases("google maps", "swiggy", "zomato", "uber", "ola", "rapido", weight = 2.0))
                addAll(patterns("""\b[0-9]+(?:\.[0-9]+)?\s?km\b""", """\bpin\s?code\s*[:\-]?\s*[0-9]{6}\b""", weight = 2.0))
                addAll(phrases("address", "landmark", "sector", "road", "nagar", weight = 1.0))
            },
        ),

        ScreenshotCategory.STUDY to CategoryEvidence(
            positive = buildList {
                addAll(phrases("syllabus", "chapter", "marks", "answer key", "question paper", "assignment", "semester", "exam", weight = 3.0))
                addAll(phrases("lecture", "notes", "tutorial", "homework", "solution", "theorem", weight = 1.5))
                addAll(patterns("""\bq\s?[0-9]{1,2}[.)]""", weight = 1.5))
            },
        ),

        ScreenshotCategory.CONTACTS to CategoryEvidence(
            positive = buildList {
                addAll(phrases("save contact", "add to contact", "add to contacts", "contact details", "call now", weight = 4.0))
                addAll(phrases("phone number", "mobile no", weight = 3.0))
            },
            negative = patterns(NON_CONTACT_NUMBER_CONTEXT.pattern, weight = 5.0),
            gate = { context ->
                context.entities.phoneNumbers.isNotEmpty() &&
                    CONTACT_CONTEXT.containsMatchIn(context.text)
            },
        ),
    )
}
