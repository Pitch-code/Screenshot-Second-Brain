package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test

/**
 * Text samples here are written to mirror what real screenshots actually
 * contain, because the roadmap gate for this module is accuracy against a
 * realistic corpus rather than against tidy synthetic strings.
 */
class ScreenshotClassifierTest {

    private val classifier = ScreenshotClassifier()

    // ------------------------------------------------------------ payments

    @Test
    fun `classifies a upi payment receipt and surfaces the amount`() {
        val result = classifier.classify(
            """
            Payment Successful
            ₹1,240.50
            Paid to RAMESH KUMAR
            UPI Ref No: 412345678901
            31 Jul 2026, 14:22
            """.trimIndent(),
        )

        assertThat(result.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(result.source).isEqualTo(CategorySource.AUTOMATIC_TEXT)
        assertThat(result.rawScore).isGreaterThan(0.0)
        assertThat(result.scoreMargin).isEqualTo(result.rawScore - result.runnerUpScore)
        assertThat(result.classifierVersion).isEqualTo(ScreenshotClassifier.VERSION)
        assertThat(result.primaryValue).isEqualTo("1,240.50")
        assertThat(result.confidence).isGreaterThan(0.6)
        assertThat(result.confidence).isWithin(0.000_001)
            .of(result.rawScore / (result.rawScore + 6.0))
    }

    @Test
    fun `picks the largest amount as the headline value`() {
        // Receipts routinely show subtotal, tax and total; the total is what matters.
        val result = classifier.classify(
            "Payment successful. Subtotal ₹450 GST ₹81 Total ₹531 debited via UPI",
        )
        assertThat(result.primaryValue).isEqualTo("531")
    }

    // ----------------------------------------------------------------- OTP

    @Test
    fun `classifies an otp message and offers copy code`() {
        val result = classifier.classify(
            "483920 is your OTP for HDFC Bank login. Valid for 10 minutes. Do not share.",
        )

        assertThat(result.category).isEqualTo(ScreenshotCategory.OTP_CODES)
        assertThat(result.primaryValue).isEqualTo("483920")
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.COPY_CODE)
    }

    // ------------------------------------------------------------- tickets

    @Test
    fun `classifies a train ticket and offers calendar action`() {
        val result = classifier.classify(
            """
            IRCTC e-Ticket
            PNR: 2456789012
            Train 12951 MUMBAI RAJDHANI
            Coach B3 Seat 42
            Departure 14 Aug 2026 17:40
            """.trimIndent(),
        )

        assertThat(result.category).isEqualTo(ScreenshotCategory.TICKETS)
        assertThat(result.primaryValue).isEqualTo("2456789012")
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.ADD_TO_CALENDAR)
    }

    @Test
    fun `classifies a movie booking as a ticket`() {
        val result = classifier.classify(
            "BookMyShow booking confirmed. PVR Phoenix. Screen 3 Row H Seat 12. Showtime 21:15",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.TICKETS)
    }

    // ---------------------------------------------------------------- wifi

    @Test
    fun `classifies a wifi credential screenshot`() {
        val result = classifier.classify("Wi-Fi Password\nSSID: CafeGuest\nPassword: Hunter2Guest!")

        assertThat(result.category).isEqualTo(ScreenshotCategory.WIFI_PASSWORDS)
        assertThat(result.primaryValue).isEqualTo("Hunter2Guest!")
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.COPY_CODE)
    }

    // ------------------------------------------------------------ products

    @Test
    fun `classifies a shopping listing and prefers the link action`() {
        val result = classifier.classify(
            """
            boAt Airdopes 141
            ₹1,299 MRP ₹4,490 71% off
            Add to Cart  Buy Now
            Free delivery by Tomorrow
            https://flipkart.com/p/boat-141
            """.trimIndent(),
        )

        assertThat(result.category).isEqualTo(ScreenshotCategory.PRODUCTS)
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.OPEN_LINK)
    }

    @Test
    fun `an Amazon product page is products, not payments, despite the price`() {
        val result = classifier.classify(
            """
            Amazon.in
            Apple iPhone 15 (128 GB) - Blue
            M.R.P.: ₹79,900
            ₹69,999 (12% off)
            FREE delivery Tomorrow
            Add to Cart
            Buy Now
            Sold by Appario Retail Private Ltd
            """.trimIndent(),
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.PRODUCTS)
    }

    @Test
    fun `a Myntra product page is products`() {
        val result = classifier.classify(
            "Myntra\nRoadster Men T-shirt\n₹599 ₹1,299 54% OFF\nADD TO BAG\nADD TO WISHLIST",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.PRODUCTS)
    }

    // ------------------------------------------------------------- recipes

    @Test
    fun `classifies a recipe from measurements and instructions`() {
        val result = classifier.classify(
            """
            Paneer Butter Masala
            Ingredients
            250 grams paneer
            2 tbsp butter
            1 cup tomato puree
            Preheat pan and simmer for 10 minutes. Serves 4.
            """.trimIndent(),
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.RECIPES)
    }

    // --------------------------------------------------------------- chats

    @Test
    fun `classifies a chat screenshot`() {
        val result = classifier.classify(
            "WhatsApp\nAmit\nonline\nyou deleted this message\ntyping...",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.CHATS)
    }

    // ----------------------------------------------------------- documents

    @Test
    fun `classifies an id document`() {
        val result = classifier.classify(
            "Government of India\nAadhaar\nDate of Birth: 12/03/1994\nValid until further notice",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.GOVERNMENT_IDS)
    }

    @Test
    fun `classifies a ration card as a government id`() {
        val result = classifier.classify(
            "Government of West Bengal\nDigital Ration Card\nFair Price Shop\nPublic Distribution System\nHead of Family",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.GOVERNMENT_IDS)
    }

    @Test
    fun `classifies a driving licence as a government id`() {
        val result = classifier.classify(
            "Union of India\nDriving Licence\nDL No MH12 20200012345\nValid Till 15-06-2040\nMinistry of Road Transport",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.GOVERNMENT_IDS)
    }

    @Test
    fun `classifies a voter id as a government id`() {
        val result = classifier.classify(
            "Election Commission of India\nElector Photo Identity Card\nEPIC No ABC1234567",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.GOVERNMENT_IDS)
    }

    // -------------------------------------------------------------- places

    @Test
    fun `classifies a maps screenshot`() {
        val result = classifier.classify(
            "Google Maps\nIndiranagar Metro\n2.4 km away\nETA 11 min\nGet directions",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.PLACES)
    }

    // ------------------------------------------------------------ contacts

    @Test
    fun `classifies a contact and offers dial`() {
        val result = classifier.classify("Save contact\nPlumber Suresh\nMobile no 9876543210")

        assertThat(result.category).isEqualTo(ScreenshotCategory.CONTACTS)
        assertThat(result.primaryValue).contains("9876543210")
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.DIAL_NUMBER)
    }

    // ---------------------------------------------------- new categories

    @Test
    fun `classifies a hotel booking as travel`() {
        val result = classifier.classify(
            "OYO Hotel booking confirmed\nCheck-in date 12 Aug\nCheck-out date 14 Aug\n2 nights stay, New Delhi",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.TRAVEL)
    }

    @Test
    fun `classifies a fitness summary as health`() {
        val result = classifier.classify(
            "Google Fit\nSteps today 8,432\nCalories burned 320 kcal\nHeart rate 72 bpm",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.HEALTH)
    }

    @Test
    fun `classifies a reading app screenshot as books`() {
        val result = classifier.classify(
            "Goodreads\nCurrently reading Atomic Habits by James Clear\n4.3 avg rating · paperback",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.BOOKS)
    }

    @Test
    fun `classifies a reddit post as links and articles`() {
        val result = classifier.classify(
            "reddit\nr/india\nPosted by u/someone\n2.4k upvotes 312 comments",
        )
        assertThat(result.category).isEqualTo(ScreenshotCategory.LINKS_ARTICLES)
    }

    // ---------------------------------------------------------- user rules

    @Test
    fun `a user rule overrides the built in scorer`() {
        // Text scores strongly as PAYMENTS, but the user has decided otherwise.
        val rules = listOf(
            UserRule(id = 7, keyword = "Zerodha", category = ScreenshotCategory.DOCUMENTS),
        )
        val result = classifier.classify(
            "Zerodha Payment successful ₹5,000 debited via UPI",
            rules,
        )

        assertThat(result.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(result.source).isEqualTo(CategorySource.USER_RULE)
        assertThat(result.matchedRuleId).isEqualTo(7)
        assertThat(result.confidence).isEqualTo(1.0)
    }

    @Test
    fun `a disabled user rule is ignored`() {
        val rules = listOf(
            UserRule(id = 7, keyword = "Zerodha", category = ScreenshotCategory.DOCUMENTS, enabled = false),
        )
        val result = classifier.classify("Zerodha Payment successful ₹5,000 debited UPI", rules)

        assertThat(result.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(result.matchedRuleId).isNull()
    }

    @Test
    fun `user rules match whole words only`() {
        val rules = listOf(
            UserRule(id = 1, keyword = "pay", category = ScreenshotCategory.STUDY),
        )
        // "Payment" must not be matched by the rule keyword "pay".
        val result = classifier.classify("Payment successful ₹100 UPI", rules)
        assertThat(result.matchedRuleId).isNull()
    }

    @Test
    fun `user rule matching is case insensitive`() {
        val rules = listOf(
            UserRule(id = 3, keyword = "swiggy", category = ScreenshotCategory.PLACES),
        )
        val result = classifier.classify("SWIGGY order delivered", rules)
        assertThat(result.matchedRuleId).isEqualTo(3)
    }

    @Test
    fun `manual classification keeps the forced category while extracting its value and action`() {
        val result = classifier.classifyAsManual(
            text = "Payment successful ₹5,000 debited via UPI",
            category = ScreenshotCategory.PRODUCTS,
        )

        assertThat(result.category).isEqualTo(ScreenshotCategory.PRODUCTS)
        assertThat(result.source).isEqualTo(CategorySource.MANUAL)
        assertThat(result.confidence).isEqualTo(1.0)
        assertThat(result.primaryValue).isEqualTo("5,000")
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.SHARE)
        assertThat(result.matchedRuleId).isNull()
        assertThat(result.classifierVersion).isEqualTo(ScreenshotClassifier.VERSION)
    }

    // ------------------------------------------------------------ fallback

    @Test
    fun `a bare amount stays unsorted while its entity remains available`() {
        val result = classifier.classify("₹250")

        assertThat(result.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(result.source).isEqualTo(CategorySource.UNSORTED)
        assertThat(result.entities.amounts).containsExactly("250")
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.COPY_TEXT)
    }

    @Test
    fun `contextual otp and explicit pnr remain the only entity fallbacks`() {
        val otp = classifier.classify("auth code: 483920")
        val pnr = classifier.classify("PNR: 2456AB7890")

        assertThat(otp.category).isEqualTo(ScreenshotCategory.OTP_CODES)
        assertThat(otp.source).isEqualTo(CategorySource.AUTOMATIC_ENTITY)
        assertThat(otp.rawScore).isEqualTo(2.0)
        assertThat(otp.confidence).isEqualTo(0.25)
        assertThat(otp.entities.otpCodes).containsExactly("483920")
        assertThat(pnr.category).isEqualTo(ScreenshotCategory.TICKETS)
        assertThat(pnr.entities.pnrCodes).containsExactly("2456AB7890")
    }

    @Test
    fun `product and menu prices are not payment evidence`() {
        val productPrice = classifier.classify("Cotton shirt size M ₹799")
        val menuPrice = classifier.classify("Cafe menu Masala dosa ₹120 Cold coffee ₹90")

        assertThat(productPrice.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(menuPrice.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(productPrice.entities.amounts).contains("799")
        assertThat(menuPrice.entities.amounts).containsAtLeast("120", "90")
    }

    @Test
    fun `generic support and order references are not payments`() {
        val support = classifier.classify("Support reference no: HELP12345. We will reply soon.")
        val order = classifier.classify("Order reference no: ORD987654 has been received")

        assertThat(support.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(order.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(support.entities.referenceIds).contains("HELP12345")
        assertThat(order.entities.referenceIds).contains("ORD987654")
    }

    @Test
    fun `a generic password is not a wifi credential`() {
        val result = classifier.classify("Account password: Hunter2Guest!")

        assertThat(result.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(result.entities.passwords).contains("Hunter2Guest!")
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.COPY_TEXT)
    }

    @Test
    fun `bare phone order and account numbers are not contacts`() {
        val bare = classifier.classify("9876543210")
        val order = classifier.classify("Order number 9876543210")
        val account = classifier.classify("Account number 9123456789")

        assertThat(bare.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(order.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(account.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(bare.entities.phoneNumbers).isNotEmpty()
        assertThat(order.entities.phoneNumbers).isNotEmpty()
        assertThat(account.entities.phoneNumbers).isNotEmpty()
    }

    @Test
    fun `equal weighted contenders abstain and preserve link action`() {
        val result = classifier.classify("Goodreads exam https://example.com/list")

        assertThat(result.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(result.source).isEqualTo(CategorySource.UNSORTED)
        assertThat(result.rawScore).isEqualTo(result.runnerUpScore)
        assertThat(result.scoreMargin).isEqualTo(0.0)
        assertThat(result.entities.urls).isNotEmpty()
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.OPEN_LINK)
    }

    @Test
    fun `winner margin is configurable`() {
        val strict = ScreenshotClassifier(
            policy = ClassificationPolicy(minimumWinnerMargin = 2.0),
        )

        // BOOKS scores 4.5 (Goodreads + reading), STUDY scores 3 (exam).
        val result = strict.classify("Goodreads reading exam")

        assertThat(result.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(result.scoreMargin).isWithin(0.001).of(1.5)
    }

    @Test
    fun `unrecognisable text is not sorted but still gets a copy action`() {
        val result = classifier.classify("asdf qwer zxcv")

        assertThat(result.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(result.source).isEqualTo(CategorySource.UNSORTED)
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.COPY_TEXT)
    }

    @Test
    fun `a bare link is not sorted but offers open link`() {
        val result = classifier.classify("https://some-blog.example/post/12")

        assertThat(result.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(result.primaryAction).isEqualTo(ScreenshotAction.OPEN_LINK)
    }

    @Test
    fun `blank text is unsorted`() {
        assertThat(classifier.classify("").category).isEqualTo(ScreenshotCategory.NOT_SORTED)
    }

    @Test
    fun `classification is deterministic`() {
        val text = "Payment Successful ₹999 UPI Ref No: 987654321012"
        val first = classifier.classify(text)
        val second = classifier.classify(text)
        assertThat(first).isEqualTo(second)
    }

    // --------------------------------------------------- accuracy corpus gate

    @Test
    fun `meets the accuracy gate across a mixed corpus`() {
        val corpus: List<Pair<String, ScreenshotCategory>> = listOf(
            "Payment successful ₹340 paid to Zomato via UPI" to ScreenshotCategory.PAYMENTS,
            "₹12,500 debited from your bank account. UTR 552341009812" to ScreenshotCategory.PAYMENTS,
            "PhonePe transaction successful. Amount ₹75. Ref no 4432190087" to ScreenshotCategory.PAYMENTS,
            "204512 is your OTP. Do not share with anyone." to ScreenshotCategory.OTP_CODES,
            "Your verification code is 8891. Expires in 5 minutes" to ScreenshotCategory.OTP_CODES,
            "IRCTC PNR 4412398760 Coach S4 Seat 18 departure 02 Sep 2026" to ScreenshotCategory.TICKETS,
            "Boarding pass IndiGo 6E-234 Gate 14 Departure 08:20" to ScreenshotCategory.TICKETS,
            "SSID HomeNet_5G network key Summer#2026rain" to ScreenshotCategory.WIFI_PASSWORDS,
            "Add to cart. Nykaa. Offer price ₹649. Free delivery" to ScreenshotCategory.PRODUCTS,
            "Ingredients 2 cups rice 1 tsp salt preheat oven serves 3" to ScreenshotCategory.RECIPES,
            "Telegram last seen recently forwarded from channel" to ScreenshotCategory.CHATS,
            "PAN Card Permanent Account Number Date of Birth 04/07/1988" to ScreenshotCategory.GOVERNMENT_IDS,
            "Uber 3.1 km away ETA 7 min get directions" to ScreenshotCategory.PLACES,
            "Semester 4 syllabus chapter 6 assignment marks 25" to ScreenshotCategory.STUDY,
            "Add to contacts mobile no 7012345678" to ScreenshotCategory.CONTACTS,
            "Amazon.in Apple iPhone 15 M.R.P. ₹79,900 ₹69,999 Add to Cart Buy Now Sold by Appario Retail" to ScreenshotCategory.PRODUCTS,
            "Myntra Roadster T-shirt ₹599 ₹1,299 54% OFF ADD TO BAG" to ScreenshotCategory.PRODUCTS,
            "Government of West Bengal Ration Card Fair Price Shop Public Distribution System" to ScreenshotCategory.GOVERNMENT_IDS,
            "Union of India Driving Licence DL No MH12 Ministry of Road Transport" to ScreenshotCategory.GOVERNMENT_IDS,
            "OYO Hotel booking confirmed check-in date 12 Aug 2 nights stay Delhi" to ScreenshotCategory.TRAVEL,
            "Google Fit steps today 8432 calories burned 320 kcal heart rate 72 bpm" to ScreenshotCategory.HEALTH,
            "Goodreads currently reading Atomic Habits paperback book review" to ScreenshotCategory.BOOKS,
            "reddit r/india posted by u/someone 2.4k upvotes 312 comments" to ScreenshotCategory.LINKS_ARTICLES,
        )

        val correct = corpus.count { (text, expected) ->
            classifier.classify(text).category == expected
        }
        val accuracy = correct.toDouble() / corpus.size

        assertThat(accuracy).isAtLeast(0.85)
    }
}
