package com.shelfie.core.billing

import java.security.MessageDigest
import java.util.Locale

/**
 * Offline validator for developer-issued "supporter codes".
 *
 * A supporter code is an alternative, Play-free way to grant the one unlock: the
 * developer hands a friend a code, they type it into Settings, and it flips the same
 * local entitlement the purchase sets. It exists because Play promo codes only
 * redeem through the in-app billing sheet and fail for sideloaded installs, test
 * accounts, and the developer's own account.
 *
 * ## Why this is safe to ship in a public repository
 *
 * The plaintext codes are never stored here — only the SHA-256 of each code's
 * normalised form. Validation re-hashes the typed input and checks membership, so
 * reading this file reveals nothing redeemable.
 *
 * Publishing the hashes is only a risk if the codes can be guessed. They cannot:
 * each code carries 16 random characters from a 31-symbol alphabet (~2^79
 * combinations), which is far beyond what brute-forcing SHA-256 against this list
 * could ever enumerate. The format prefix and grouping are cosmetic.
 *
 * ## What this is and is not
 *
 * This is a soft unlock for a handful of friends, not a licensing or anti-piracy
 * system. Because the app is offline and source-available, there is no server to
 * revoke a leaked code or to enforce single use — a code works for anyone who holds
 * it, for as long as this build is installed. Distinct per-friend codes exist so a
 * leak is contained to one code rather than to the whole set.
 */
object SupporterCodes {

    /**
     * Reduces any typed code to its canonical form before hashing: upper-cased,
     * with every non-alphanumeric character (spaces, dashes the user may or may not
     * have typed) removed. The generator hashes this same canonical form, so
     * "shlf sjes…", "SHLF-SJES-…" and "shlfsjes…" all match.
     */
    private fun normalise(raw: String): String =
        raw.uppercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** True when [raw] normalises to a code whose hash is in the issued set. */
    fun isValid(raw: String): Boolean {
        val normalised = normalise(raw)
        if (normalised.isEmpty()) return false
        return sha256Hex(normalised) in HASHES
    }

    /**
     * SHA-256 of the normalised form of each issued supporter code. Generated
     * out-of-band; the plaintext codes live only with the developer.
     */
    private val HASHES: Set<String> = setOf(
        "aa4eec750ed448c1efea1de1a6db735f7d1999744bbe6203009b8a890450cb6a",
        "950e9b4c46aade7b47b18f103c209725c691a6210c451d0f82ce6fd1f95eaca4",
        "08506353794bd58561edfaf1e394ccfef92c92b9d9d57907e735af4ab6fb62f3",
        "e04369db66ae76f8c4239e352db910c6065a614a44a0a9f1c0fc318777ef8558",
        "144934f17e3984171ed1854464a2d30f562be171d676fe269d7995d8a7dafc65",
        "850b674cdfe59ea77117df22f6ee636fb935cce366e5e9f54c76c1b57a80568a",
        "7d4b45b9f5b17dcb0d9a5cdd59c56b5d9073c835216991bcba51709664102df3",
        "f90e5a3063262f9d74eef832b404521392d0e9dd623fdb3d75bc476c281c118c",
        "5eff86e86097952d285a217abaca9ba6867ad7b1f6631db8877855ef50c22131",
        "15246d9e29effb72f48a4b2aaadcf5c0d99eb9dab22c21ab550eda89630ae153",
        "92369e077735895e91757a6ab0120770aea116d7d78d1614f99216e850d3881d",
        "7d36a152a228622eda8c5a112f83de76261f99f0f304e163d7186ee01467fbeb",
        "bbd1855ebda5a6e44fdb9e8313c2e651a7a4c8cc6cf3ae10691be725c499583f",
        "406f790d1e5c6ef1f1574e7491ea72c563c0214d58e4ba7cf2a161db465d9ea9",
        "4d18c9bcb2fcdd5250dd5a0c021b10a4933d5ea96880bc11603d19ff0e493029",
        "6cb2677dd1e8b853de3c2b31ceb61f5d9c08b8f29b8d283dc32e5aedc9be7f46",
        "e7514d4df817a7c36a28baf4145abe9b52db7010be2e8ee426f8aa13b68acaf0",
        "4c632cc59707044bc224e8203dc131ec2e211fdc2353fe3c835b6b5a00f608a8",
        "4685d83f96e419d3136586319489720cbf69b7963146491e0f3ff8bfbc70ebd2",
        "1b92a8455ca1b62917b998d19a942311f923c98ffacb38034fd8217a0612b24d",
        "3f1483e18a1831683c067be9aff22486352a729421c26e985a74eb097c0e56dd",
        "e21c5c42a4c0a395bb8e0c37e3f2bed6bb141a007b3e8747eb5511cc3eb9435e",
        "491f9822192b00beec93069f02236a781a3d05b08d7540c95141af9a7c7dff54",
        "c7a5e095547838f481aa2c3a1202375d080bc619dc98ca476fcb42af2fd406f6",
        "8bee4f0fcae9fb19a0de5081ee4f2a0d1392b7654907cc214cfb741b35e2f1a1",
        "496b38d34857486d57390af58989edb248a63fd2f918e4b311f60b70e4d45a6d",
        "bfa6ee1adb8e89edbc722c727a3af2bcb18e4ae1b162662bb630e0ce081eea50",
        "f3b0f44d25b779b3a7c316a08c2248108a7ea29e3a5bf0801ac70593a35eec10",
        "bc2aa6f88fe98fce63986c05a10aaea3193d4312ed92c8faac9f0fb06ed7e7a6",
        "420afee838e175543d9ae24f96ba3a69d273d839b92ee74f04dfe5713e71e064",
        "c151731d2b21c729625fce5ea1c381f3c4d8168326d135a5524ff585b19c918c",
        "60acd9d9b45d0bf83f84b5f2c486da39b8f41fdc68413b88568a94e77c66059f",
        "c8cee702d440c8cb238e2eb2f62e62f1efcb928fa9abf092781a1cc3bec9c2f2",
        "b5f1359b3f63313cdd6de38f0714e566701f0ff337dbabc37dfbe0cc8ff073c0",
        "c62392fe351143a22238e999a55c46e14d8ff8ff803bb3b13f97aa7c2b6be9c5",
        "ab7d3ebb583368cb741271da8a2ec498c586da45987cb37fd768e6a0cda92299",
        "934b47cca9806120571dd60e64eb325f64ee723dac66aaf5a75bd59e4a9699f3",
        "be46d699d958c471e2eb42c92f66451e1d7e9a98f5ae221a1f0444cef79be6d3",
        "7db82f3290f1019212d41e5677439ed8b3202f2f0705c15a408c75363d42cc32",
        "595fea74f570be520a54f332ceabc94cd35ad73620ee79b829959996dd11974f",
        "7873570f515c07db68ca5544bbf2df996fe19af6343f033e60e7f856176d1550",
        "cce032aa308b71aa43b2c3d10df5571c186fa909ad3f322778c658db0165ff34",
        "f123b6be649283c00a811dfa243075872d4711b19078332a2ab9690ba55b5924",
        "9fd39821e0b79ae8265b2a0576d5d84a4c1b9696eb3e977bb1a81e70948418d7",
        "d634bf244247aedb8ba4cce7e9e05193441ca28609b33842e9f182f03c86a1ad",
        "ca09dc3cb391ff86e52a308f9b62027143ef8204be35a588df6b01cfe1a1569c",
        "d8852ab24a94fb5379bb452516b28e0dfc38272472ce3a4effff260e0deb7af6",
        "f11f773f2f740e44b8c4fef409b2459645cd1bcd4afe434adf147dd0a9d57bb2",
        "868efdadd66032667e171ebffc9af5d21e5196d0c399385b4a5a034a0f895eac",
        "61b3a9b75ed3a032300a89b1e8386567cace5e13d79860beb2556df28f7d82e4",
        "e6657fe8cfc3016a72486cee7e9e1305ceb5059156b99808ae39ca090e283489",
        "d90492800f3c90ffe9e01dec141250b4d40011dc8b09a69e6c3947fc4de19729",
        "06e410d98ec4b0ccf74f321812d4bba9b5844c54fe27ae339e3af7d40cd3c735",
        "0f68368e8c1a44a4919adf0bd117b16b375e5e0d496d10ca59140d057717b5a7",
        "4b04148c4a3ee2fd1666e31912cf055e084efba034a37c77b01097aa49cdf32e",
        "c70435fa0c3f6e6daea081798fa2cb02755952b8131b3c7c7d5ce4e16dc79bec",
        "f2e21cf146ca3565b8461d7aab8ee89fb682a58b7d5cf2715acff6ebd1b7eebd",
        "fb775b59796d5060a7d31ceb420cd89c46a0c7dc5a92cf3d3b568a8ef6a4307c",
        "1bc80341269f83edd804c60ecdcc6debab5654807060e7505fa68891efcdde29",
        "90f96715d7ff2f39193e1ee620c367a4b325d03424d3a43fbc03572b1a82acbe",
        "27e73fa4090565027d803afe4653fe82b4e1b771963c59cc616ad08d56a8b253",
        "748c8cf321740d0d4431bcacf7e6cd7e10291b99465fd3eb615922a075ed4364",
        "93450a5e1507e20fbee685dd46bee8bf7bb97d37d4086d0d1070411dbab8981f",
        "fbe004c8bebdc06725437fc53744235e37a9639b07a15467ce1103f0b720b598",
        "82831aa0946535009ded709d120c5d2bcb54e63c4fb041e4f966b5ae0612b5b9",
        "688e87baa09da26e31e7f1c7339ca31046ba790260507259d01fc6be3d8c7d72",
        "0969cbc2ed4e6c06643858c92e78b541a23e7dc9dbdb26710fa4d09e0905063e",
        "b13a8a579c90156eba1d92bbfea1d2a955e98244a4ee3f0671abaefce9ee3abf",
        "f01bc836b1a1b73e6f392e602e209f2dd11bd5111fb32c3e982ae7870279d8c7",
        "4f53b33a246d73c7f826386bfbbde5baf71e8552f8690e9e57053e6247eb137f",
        "b39fd04745edc2e034899c7abeb2c0f1c30951eba36d74e2641f440d6055c050",
        "061beb2e51a4967918c6127fffc01081b08d66de9c3cc69e40a6abeb00222a47",
        "420b7bb66746231e06bf57c8e971611e6fba82161055a4515b33220cfd48f541",
        "111af495ee314ae3f444c343167900dd6c70b51b7b8806564c9ea5a0a14cfade",
        "c8ff134ed84e0cafd51c838dce83044118876846faed069918265773818eb334",
        "0b897eb0024bcc2258c996eb6a7705fad015ee053e07046aa4e0a23a98c9dc5a",
        "e33e1e63125e8fe098b5d83b362d5e707b46e132d39fdfc0b5f6d738286e5ad2",
        "0a283dfee507fed5cb487dd4791ea119f217f94d824da16d9a508065addc4fb0",
        "93ff07785bce7651d50695e20840d232e6bb7db6da2d0184f197ff33219212cb",
        "96d57403e30b25c22a00006b555880ff96a27dde1fef615553af45f8f175d614",
        "99dd4f434ba1c60963e24ae1ff570d21df16db320892196573d90b5f1caa199a",
        "edc26ef68fe760786dca2f935dfa3de70a8bc60a4f6fd2c0f2c7cec2f275d034",
        "e6c476ed99285a40f6b3735193674948297c65cf3f591e290227d0f1509a6878",
        "a0f486b453349e931117bf7ba15cf025600317aa9ec2264d2345eec42ad43c63",
        "350e035d837a9207fe60ac99e391ac751b7fad4366e8c6d4bd23546dff7295dc",
        "5a9b7a486f161100560ad24b85449bc44861fcdd9af2694841d91e66ef886530",
        "cf0a5871e3ddaaa4f178dab3ce4ec4ebb4c2c483d9f453a22424968cc7b204a4",
        "90095554b50362c01de866f3ec20edd8a1e2019faa1ff0def19f4e3f9b93d21d",
        "0662aa4cebf73d8d5692d84bf83368207aa66d8b57889b5f3c4d390402826adf",
        "706936d66ffb54086f5dee3414c14e4fd84fcb9f15a001743b229ecafa5ab1fc",
        "2af267e5b664fca671553fe3fc4fb4a1b91a4f31ffc1accc5e6b80ca2046cae5",
        "9dab4cf7f6b742add6b57483390e4dadd010d774cfe095aa6d228d62b500a5e9",
        "5f076f37ba9e6b1bdf05ca84cc7459ec04a61beffbf5ba5d65798da708f3d0c3",
        "ddfbda1a5c53c23bc53b10448848427cdf83f806db4b59eaf767e267483601dd",
        "0f15f35aff7594c5eb7eeff814074db70502026591a9afd01ec686bfba99779f",
        "f3912ba6a0059bb809527e523e5a2d81d7a11bcc5a59413b08c3000afebddbaa",
        "94b4d518e600fb48a743d7756e6e56fe78ad56bc4c963eaa4a08f788d490ab29",
        "c9c716c34e0976e9c28b3ef92f81ab489304efeb2bf75e524517d80b55a23960",
        "73fadf4c16f9a524232b31874153c8baaeddcf501c44f12e44b7676acdf279b2",
        "4fe882c453df5fbe4e0152563b552fe59f6dba480422e67ba4531574e64dbb72",
    )
}
