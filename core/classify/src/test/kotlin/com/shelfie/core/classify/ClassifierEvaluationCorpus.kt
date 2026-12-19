package com.shelfie.core.classify

import com.shelfie.core.model.ScreenshotCategory

/**
 * Locked, deterministic text-classification corpus.
 *
 * These are screenshot-shaped samples, not a mirror of the signal tables. They
 * include redundant UI text, identifiers, collisions, OCR damage, and intentional
 * abstentions. Add cases when a production failure is found; do not silently
 * rewrite old cases to match a classifier change.
 *
 * Visual-only categories are excluded because this corpus contains stored OCR text,
 * not pixels or image-label output.
 */
internal object ClassifierEvaluationCorpus {

    private val PAYMENTS = ScreenshotCategory.PAYMENTS
    private val OTP_CODES = ScreenshotCategory.OTP_CODES
    private val TICKETS = ScreenshotCategory.TICKETS
    private val WIFI_PASSWORDS = ScreenshotCategory.WIFI_PASSWORDS
    private val PRODUCTS = ScreenshotCategory.PRODUCTS
    private val CHATS = ScreenshotCategory.CHATS
    private val DOCUMENTS = ScreenshotCategory.DOCUMENTS
    private val RECIPES = ScreenshotCategory.RECIPES
    private val PLACES = ScreenshotCategory.PLACES
    private val STUDY = ScreenshotCategory.STUDY
    private val CONTACTS = ScreenshotCategory.CONTACTS
    private val GOVERNMENT_IDS = ScreenshotCategory.GOVERNMENT_IDS
    private val TRAVEL = ScreenshotCategory.TRAVEL
    private val HEALTH = ScreenshotCategory.HEALTH
    private val BOOKS = ScreenshotCategory.BOOKS
    private val LINKS_ARTICLES = ScreenshotCategory.LINKS_ARTICLES
    private val NOT_SORTED = ScreenshotCategory.NOT_SORTED

    val cases: List<ClassifierEvaluationCase> = listOf(
        // Completed payments and banking confirmations.
        case("pay-en-01", PAYMENTS, "Payment Successful\n₹1,240.50\nPaid to RAMESH KUMAR\nUPI Ref No: 412345678901"),
        case("pay-en-02", PAYMENTS, "₹12,500 debited from A/c XX3041 on 02 Sep 2026"),
        case("pay-en-03", PAYMENTS, "PhonePe transaction successful. Amount ₹75. UPI Ref No 4432190087"),
        case("pay-en-04", PAYMENTS, "NEFT transfer successful\nMoney sent ₹8,000\nUTR No. N26202608140012"),
        case("pay-en-05", PAYMENTS, "Your account was credited with INR 2,950 today"),
        case("pay-hi-01", PAYMENTS, "भुगतान सफल\n₹650\nUPI Ref No 563412908712", language = CorpusLanguage.HINDI),
        case("pay-mr-01", PAYMENTS, "पेमेंट यशस्वी\n₹1,100\nUTR 778899001122", language = CorpusLanguage.MARATHI),
        case("pay-hg-01", PAYMENTS, "payment ho gaya ₹450 UPI se, paid to Mohan", language = CorpusLanguage.HINGLISH),
        case("pay-ocr-01", PAYMENTS, "Payrnent successtul ₹845 paicl tc Rina", expected = NOT_SORTED, kind = CorpusKind.OCR_CORRUPTION),
        case("pay-ocr-02", PAYMENTS, "Rs. 500 debitecl frorn account XX91", expected = NOT_SORTED, kind = CorpusKind.OCR_CORRUPTION),

        // Contextual one-time codes.
        case("otp-en-01", OTP_CODES, "483920 is your OTP for HDFC Bank login. Valid for 10 minutes."),
        case("otp-en-02", OTP_CODES, "Your verification code is 8891. Expires in 5 minutes."),
        case("otp-en-03", OTP_CODES, "One-time password: 771204. Never share this code."),
        case("otp-en-04", OTP_CODES, "Security code 552188 for sign in. Do not share."),
        case("otp-hi-01", OTP_CODES, "आपका ओटीपी 630194 है। इसे साझा न करें।", language = CorpusLanguage.HINDI),
        case("otp-mr-01", OTP_CODES, "पडताळणी कोड 729144 आहे", language = CorpusLanguage.MARATHI),
        case("otp-ocr-01", OTP_CODES, "0TP: 440291 valid for 3 minutes", kind = CorpusKind.OCR_CORRUPTION),
        case("otp-ocr-02", OTP_CODES, "Your 0T P code is 551902", expected = NOT_SORTED, kind = CorpusKind.OCR_CORRUPTION),

        // Transport and event tickets.
        case("ticket-en-01", TICKETS, "IRCTC e-Ticket\nPNR: 2456789012\nTrain 12951\nCoach B3 Seat 42\nDeparture 14 Aug 2026"),
        case("ticket-en-02", TICKETS, "Boarding Pass\nIndiGo 6E 234\nGate 14\nSeat 8A\nDeparture 08:20"),
        case("ticket-en-03", TICKETS, "BookMyShow booking confirmed\nPVR Phoenix\nMovie 21:15\nScreen 3 Row H Seat 12"),
        case("ticket-en-04", TICKETS, "redBus booking confirmed\nBus Pune to Goa\nSeat U4\nDeparture 22:30"),
        case("ticket-en-05", TICKETS, "PNR No: AB12CD34\nPassenger A Shah"),
        case("ticket-hi-01", TICKETS, "ट्रेन टिकट कन्फर्म\nPNR 4512789032\nसीट 24", language = CorpusLanguage.HINDI),
        case("ticket-mr-01", TICKETS, "रेल्वे तिकीट\nPNR 7812345098\nTrain 12124 Coach S2", language = CorpusLanguage.MARATHI),
        case("ticket-hg-01", TICKETS, "train ticket confirm PNR 6677889900 seat 18", language = CorpusLanguage.HINGLISH),
        case("ticket-ocr-01", TICKETS, "B0arding p4ss 6E213 G4te I2 Se4t 9C", expected = NOT_SORTED, kind = CorpusKind.OCR_CORRUPTION),

        // Network credentials require both network and credential context.
        case("wifi-en-01", WIFI_PASSWORDS, "Wi-Fi Password\nSSID: CafeGuest\nPassword: Hunter2Guest!"),
        case("wifi-en-02", WIFI_PASSWORDS, "SSID HomeNet_5G\nNetwork key Summer#2026rain"),
        case("wifi-en-03", WIFI_PASSWORDS, "Hotspot\nNetwork name: Pixel Guest\nPassword: roadTrip88"),
        case("wifi-en-04", WIFI_PASSWORDS, "WPA2 passphrase: MapleTree!45\nWiFi Home Upstairs"),
        case("wifi-en-05", WIFI_PASSWORDS, "Connect to network Office-Guest\nWi-fi key: Welcome#2026"),
        case("wifi-ocr-01", WIFI_PASSWORDS, "Wl-Fl Passw0rd\nSSlD Cafe\nHunteR22026", expected = NOT_SORTED, kind = CorpusKind.OCR_CORRUPTION),

        // Product listings and shopping intent.
        case("product-en-01", PRODUCTS, "boAt Airdopes 141\n₹1,299 MRP ₹4,490 71% off\nAdd to Cart\nBuy Now\nFree delivery"),
        case("product-en-02", PRODUCTS, "Amazon.in\nApple iPhone 15\nM.R.P. ₹79,900\n₹69,999 12% off\nSold by Appario\nBuy Now"),
        case("product-en-03", PRODUCTS, "Myntra Roadster T-shirt\n₹599 54% OFF\nADD TO BAG\nADD TO WISHLIST"),
        case("product-en-04", PRODUCTS, "Nykaa lipstick\nOffer price ₹649\nRatings 4.3\nAdd to cart"),
        case("product-en-05", PRODUCTS, "Croma 55 inch television\nNo cost EMI\nIn stock\nFree delivery\n₹42,990"),
        case("product-hi-01", PRODUCTS, "कॉटन कुर्ता ₹899\nअभी खरीदें\nकार्ट में जोड़ें", language = CorpusLanguage.HINDI),
        case("product-mr-01", PRODUCTS, "शूज ₹1,499\nखरेदी करा\nकार्टमध्ये जोडा", language = CorpusLanguage.MARATHI),
        case("product-hg-01", PRODUCTS, "headphones ₹999 abhi kharido cart mein add", language = CorpusLanguage.HINGLISH),
        case("product-low-01", PRODUCTS, "Amazon Echo Dot ₹4,499", expected = NOT_SORTED, kind = CorpusKind.ABSTENTION),

        // Messaging UI.
        case("chat-en-01", CHATS, "WhatsApp\nAmit\nonline\ntyping…\nThis message was deleted"),
        case("chat-en-02", CHATS, "Telegram\nlast seen recently\nForwarded from News channel"),
        case("chat-en-03", CHATS, "Instagram\nReplied to your message\nSeen"),
        case("chat-en-04", CHATS, "Messenger\nVoice message 0:24\nreacted to your message"),
        case("chat-en-05", CHATS, "Snapchat\nTyping…\nonline"),

        // Government-issued identity documents.
        case("gov-en-01", GOVERNMENT_IDS, "Government of India\nAadhaar\nDate of Birth 12/03/1994"),
        case("gov-en-02", GOVERNMENT_IDS, "Income Tax Department\nPAN Card\nPermanent Account Number ABCDE1234F"),
        case("gov-en-03", GOVERNMENT_IDS, "Republic of India\nPassport No Z1234567\nDate of Birth 04 Jul 1990"),
        case("gov-en-04", GOVERNMENT_IDS, "Union of India\nDriving Licence\nDL No MH12 20200012345\nValid Till 2040"),
        case("gov-en-05", GOVERNMENT_IDS, "Election Commission of India\nVoter ID\nEPIC No ABC1234567"),
        case("gov-en-06", GOVERNMENT_IDS, "Government of West Bengal\nDigital Ration Card\nHead of Family"),

        // Accommodation and trip planning, separate from transport tickets.
        case("travel-en-01", TRAVEL, "OYO Hotel booking\nCheck-in date 12 Aug\nCheck-out date 14 Aug\n2 nights stay Delhi"),
        case("travel-en-02", TRAVEL, "Airbnb room booking\nGuest house in Jaipur\n3 nights stay"),
        case("travel-en-03", TRAVEL, "Travel itinerary\nTrip to Kerala\nSightseeing on day 2"),
        case("travel-en-04", TRAVEL, "Holiday package\nBeach resort Goa\n5 nights stay"),
        case("travel-en-05", TRAVEL, "Booking.com\nHotel Blue Orchid\nCheck-in date 18 Sep\nCheck-out date 20 Sep"),

        // Health and fitness summaries.
        case("health-en-01", HEALTH, "Google Fit\nSteps today 8,432\nCalories burned 320 kcal\nHeart rate 72 bpm"),
        case("health-en-02", HEALTH, "Blood pressure 120/80\nPulse 74 bpm\nMedical report"),
        case("health-en-03", HEALTH, "Prescription\nMetformin 500 mg\nBlood sugar review"),
        case("health-en-04", HEALTH, "Strava workout\nExercise 5.2 km\nCalories 410 kcal"),
        case("health-en-05", HEALTH, "Body mass index 22.4\nDiet and fitness plan"),

        // Reading and books.
        case("book-en-01", BOOKS, "Goodreads\nCurrently reading Atomic Habits\nPaperback\nBook review"),
        case("book-en-02", BOOKS, "Kindle\nChapter 8\nBookmark\nNovel by Arundhati Roy"),
        case("book-en-03", BOOKS, "Audible\nThe Psychology of Money\nAuthor Morgan Housel"),
        case("book-en-04", BOOKS, "ISBN 9780143450832\nHardcover\nWant to read"),
        case("book-en-05", BOOKS, "Reading list\nFiction and non-fiction\nFive book reviews"),

        // Saved web pages, articles, and forums.
        case("link-en-01", LINKS_ARTICLES, "reddit\nr/india\nPosted by u/someone\n2.4k upvotes\n312 comments"),
        case("link-en-02", LINKS_ARTICLES, "Wikipedia\nHistory of Mumbai\nRead more\n12 min read"),
        case("link-en-03", LINKS_ARTICLES, "Quora\nAnswer by Priya\nContinue reading\nComments"),
        case("link-en-04", LINKS_ARTICLES, "Hacker News\nPosted by pg\n428 upvotes\n96 comments"),
        case("link-en-05", LINKS_ARTICLES, "Technology blog post\nPublished on 12 August\nShare article\n6 min read"),

        // Formal non-government documents.
        case("doc-en-01", DOCUMENTS, "Certificate of Completion\nAdvanced Kotlin Course\nIssued on 12 Aug 2026"),
        case("doc-en-02", DOCUMENTS, "Rental Agreement\nTenant and landlord\nRegistration No MH20261234"),
        case("doc-en-03", DOCUMENTS, "Insurance Policy\nPolicy Number HL998812\nPolicy holder Neha\nExpiry date 31/12/2027"),
        case("doc-en-04", DOCUMENTS, "Offer Letter\nSoftware Engineer\nJoining date 01 Sep 2026"),
        case("doc-en-05", DOCUMENTS, "Policy number MV441209\nInsured person R Khan\nExpiry date 14 Mar 2027"),
        case("doc-en-06", DOCUMENTS, "University enrolment certificate\nRegistration no 2026CS184"),

        // Recipes.
        case("recipe-en-01", RECIPES, "Paneer butter masala\nIngredients\n250 grams paneer\n2 tbsp butter\nSimmer 10 minutes\nServes 4"),
        case("recipe-en-02", RECIPES, "Banana bread recipe\nPreheat oven\n2 cups flour\nBake 40 minutes"),
        case("recipe-en-03", RECIPES, "Prep time 15 min\nCook time 25 min\n1 tsp salt\nGarnish with coriander"),
        case("recipe-en-04", RECIPES, "Ingredients\n500 grams chicken\nMarinate overnight\nSaute and simmer"),
        case("recipe-en-05", RECIPES, "Serves 3\n1 cup rice\n2 cups water\nRecipe instructions"),

        // Maps and physical places.
        case("place-en-01", PLACES, "Google Maps\nIndiranagar Metro\n2.4 km away\nETA 11 min\nGet directions"),
        case("place-en-02", PLACES, "Uber\n3.1 km away\nETA 7 min\nMG Road"),
        case("place-en-03", PLACES, "Cafe Coffee Day\nOpen now\nAddress 12 Park Road\nDirections"),
        case("place-en-04", PLACES, "Landmark Forum Mall\nSector 5\n1.8 km\nGet directions"),
        case("place-en-05", PLACES, "Rapido pickup\nNearby driver\nETA 4 min\nKoramangala"),

        // Study material.
        case("study-en-01", STUDY, "Semester 4 syllabus\nChapter 6\nAssignment\nMarks 25"),
        case("study-en-02", STUDY, "Exam question paper\nQ1. Prove the theorem\nMarks 10"),
        case("study-en-03", STUDY, "Answer key\nPhysics tutorial\nSolution for Q 4)"),
        case("study-en-04", STUDY, "Lecture notes\nCalculus theorem\nHomework"),
        case("study-en-05", STUDY, "Computer science assignment\nSemester 2\nSubmission Friday"),

        // Contact cards with explicit save/call intent.
        case("contact-en-01", CONTACTS, "Save contact\nPlumber Suresh\nMobile no 9876543210"),
        case("contact-en-02", CONTACTS, "Add to contacts\nDr Mehta\nPhone number +91 8123456789"),
        case("contact-en-03", CONTACTS, "Contact details\nAnita Sharma\nMobile no 7012345678"),
        case("contact-en-04", CONTACTS, "Call now\nAC repair Ravi\n+91 9988776655"),
        case("contact-en-05", CONTACTS, "Save contact\nTaxi driver\n9000012345"),
        case("contact-en-06", CONTACTS, "Add to contact\nElectrician\n7890123456"),

        // Hard negatives: entities remain extractable, but context must abstain.
        negative("neg-price-01", "Cafe menu\nMasala dosa ₹120\nCold coffee ₹90", CorpusKind.HARD_NEGATIVE),
        negative("neg-price-02", "Cotton shirt size M ₹799", CorpusKind.HARD_NEGATIVE),
        negative("neg-price-03", "Consultation fee Rs. 500 per visit", CorpusKind.HARD_NEGATIVE),
        negative("neg-price-04", "Petrol price ₹104.21 per litre", CorpusKind.HARD_NEGATIVE),
        negative("neg-ref-01", "Support reference no: HELP12345. We will reply soon.", CorpusKind.HARD_NEGATIVE),
        negative("neg-ref-02", "Order reference no: ORD987654 has been received", CorpusKind.HARD_NEGATIVE),
        negative("neg-ref-03", "Complaint reference ID CMP202612. Status open.", CorpusKind.HARD_NEGATIVE),
        negative("neg-ref-04", "Courier tracking reference no TRK778899", CorpusKind.HARD_NEGATIVE),
        negative("neg-password-01", "Account password: Hunter2Guest!", CorpusKind.HARD_NEGATIVE),
        negative("neg-password-02", "New password: VioletRiver22", CorpusKind.HARD_NEGATIVE),
        negative("neg-password-03", "Login password - secretValue99", CorpusKind.HARD_NEGATIVE),
        negative("neg-phone-01", "9876543210", CorpusKind.HARD_NEGATIVE),
        negative("neg-phone-02", "Order number 9876543210", CorpusKind.HARD_NEGATIVE),
        negative("neg-phone-03", "Account number 9123456789", CorpusKind.HARD_NEGATIVE),
        negative("neg-phone-04", "Customer ID 9988776655", CorpusKind.HARD_NEGATIVE),
        negative("neg-ticket-01", "Support ticket raised. Issue reference 441122", CorpusKind.HARD_NEGATIVE),
        negative("neg-ticket-02", "Helpdesk ticket resolved by agent", CorpusKind.HARD_NEGATIVE),
        negative("neg-payment-01", "Payment due ₹850. Pay now before Friday", CorpusKind.HARD_NEGATIVE),
        negative("neg-payment-02", "UPI accepted here. Tea ₹20", CorpusKind.HARD_NEGATIVE),
        negative("neg-payment-03", "Invoice total ₹2,400 Reference No INV88221", CorpusKind.HARD_NEGATIVE),
        negative("neg-contact-01", "For OTP help call 9876543210", CorpusKind.HARD_NEGATIVE),
        negative("neg-wifi-01", "How to reset WiFi password", CorpusKind.HARD_NEGATIVE),
        negative("neg-doc-01", "Order document reference number DOC77881", CorpusKind.HARD_NEGATIVE),
        negative("neg-otp-01", "Delivering to Bengaluru 560001 by Tuesday", CorpusKind.HARD_NEGATIVE),
        negative("neg-otp-02", "PIN code 400001", CorpusKind.HARD_NEGATIVE),
        negative("neg-pnr-01", "Part number PNRX245678 for replacement fan", CorpusKind.HARD_NEGATIVE),
        negative("neg-product-01", "Restaurant menu\nBurger ₹199\nPizza ₹349", CorpusKind.HARD_NEGATIVE),
        negative("neg-product-02", "Amazon shares trade at $190\nMarket news", CorpusKind.HARD_NEGATIVE),
        negative("neg-gov-01", "Aadhaar update service available online", CorpusKind.HARD_NEGATIVE),
        negative("neg-gov-02", "PAN card application status pending", CorpusKind.HARD_NEGATIVE),
        negative("neg-plain-01", "remember to water the balcony plants tomorrow"),
        negative("neg-plain-02", "asdf qwer zxcv"),
        negative("neg-link-01", "https://example.com/unlabelled-page"),
        negative("neg-email-01", "hello@example.com"),
        negative("neg-date-01", "14 Aug 2026 18:30"),

        // Deliberate category collisions. A map iteration order must never decide these.
        negative("amb-01", "Goodreads exam", CorpusKind.AMBIGUITY),
        negative("amb-02", "Kindle syllabus", CorpusKind.AMBIGUITY),
        negative("amb-03", "Certificate course exam", CorpusKind.AMBIGUITY),
        negative("amb-04", "WhatsApp assignment semester online", CorpusKind.AMBIGUITY),
        negative("amb-05", "Google Maps add to cart directions", CorpusKind.AMBIGUITY),
        negative("amb-06", "Reddit recipe", CorpusKind.AMBIGUITY),
        negative("amb-07", "Hotel booking train departure", CorpusKind.AMBIGUITY),
        negative("amb-08", "Goodreads semester https://example.com/list", CorpusKind.AMBIGUITY),
    )

    private fun case(
        id: String,
        truth: ScreenshotCategory,
        text: String,
        expected: ScreenshotCategory = truth,
        kind: CorpusKind = CorpusKind.POSITIVE,
        language: CorpusLanguage = CorpusLanguage.ENGLISH,
    ) = ClassifierEvaluationCase(
        id = id,
        text = text,
        truthCategory = truth,
        expectedDecision = expected,
        kind = kind,
        language = language,
    )

    private fun negative(
        id: String,
        text: String,
        kind: CorpusKind = CorpusKind.NOT_SORTED,
    ) = case(
        id = id,
        truth = NOT_SORTED,
        text = text,
        expected = NOT_SORTED,
        kind = kind,
    )
}

internal data class ClassifierEvaluationCase(
    val id: String,
    val text: String,
    /** Semantic label used for precision and coverage, even when abstention is expected. */
    val truthCategory: ScreenshotCategory,
    /** Locked classifier outcome. Some damaged positives intentionally abstain. */
    val expectedDecision: ScreenshotCategory,
    val kind: CorpusKind,
    val language: CorpusLanguage,
)

internal enum class CorpusKind {
    POSITIVE,
    HARD_NEGATIVE,
    OCR_CORRUPTION,
    AMBIGUITY,
    ABSTENTION,
    NOT_SORTED,
}

internal enum class CorpusLanguage {
    ENGLISH,
    HINDI,
    MARATHI,
    HINGLISH,
}
