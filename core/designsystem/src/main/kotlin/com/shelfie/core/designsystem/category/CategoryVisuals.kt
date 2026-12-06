package com.shelfie.core.designsystem.category

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.Checkroom
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Fastfood
import androidx.compose.material.icons.outlined.Landscape
import androidx.compose.material.icons.outlined.Notes
import androidx.compose.material.icons.outlined.Pets
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.FitnessCenter
import androidx.compose.material.icons.outlined.Luggage
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Newspaper
import androidx.compose.material.icons.outlined.ConfirmationNumber
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Flight
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.HomeWork
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Pin
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.ShoppingBag
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.Work
import androidx.compose.ui.graphics.vector.ImageVector
import com.shelfie.core.designsystem.R
import com.shelfie.core.model.FolderIcon
import com.shelfie.core.model.ScreenshotCategory

/**
 * Display label and icon for each category.
 *
 * Labels are string resources rather than literals so the app can be localised —
 * the launch market is multilingual, and hardcoded English would make that a
 * rewrite rather than a translation.
 *
 * Every category carries an icon as well as a colour, so meaning is never encoded
 * in colour alone.
 */
@get:StringRes
val ScreenshotCategory.labelRes: Int
    get() = when (this) {
        ScreenshotCategory.PAYMENTS -> R.string.category_payments
        ScreenshotCategory.OTP_CODES -> R.string.category_otp
        ScreenshotCategory.TICKETS -> R.string.category_tickets
        ScreenshotCategory.WIFI_PASSWORDS -> R.string.category_wifi
        ScreenshotCategory.PRODUCTS -> R.string.category_products
        ScreenshotCategory.CHATS -> R.string.category_chats
        ScreenshotCategory.DOCUMENTS -> R.string.category_documents
        ScreenshotCategory.RECIPES -> R.string.category_recipes
        ScreenshotCategory.PLACES -> R.string.category_places
        ScreenshotCategory.STUDY -> R.string.category_study
        ScreenshotCategory.CONTACTS -> R.string.category_contacts
        ScreenshotCategory.GOVERNMENT_IDS -> R.string.category_government_ids
        ScreenshotCategory.TRAVEL -> R.string.category_travel
        ScreenshotCategory.HEALTH -> R.string.category_health
        ScreenshotCategory.BOOKS -> R.string.category_books
        ScreenshotCategory.LINKS_ARTICLES -> R.string.category_links
        ScreenshotCategory.PHOTOS -> R.string.category_photos
        ScreenshotCategory.PETS_ANIMALS -> R.string.category_pets
        ScreenshotCategory.VEHICLES -> R.string.category_vehicles
        ScreenshotCategory.FOOD_PHOTOS -> R.string.category_food_photos
        ScreenshotCategory.NATURE_SCENERY -> R.string.category_nature
        ScreenshotCategory.FASHION_OUTFITS -> R.string.category_fashion
        ScreenshotCategory.NOTES_PHOTO -> R.string.category_notes_photo
        ScreenshotCategory.NOT_SORTED -> R.string.category_not_sorted
    }

val ScreenshotCategory.icon: ImageVector
    get() = when (this) {
        ScreenshotCategory.PAYMENTS -> Icons.Outlined.AccountBalanceWallet
        ScreenshotCategory.OTP_CODES -> Icons.Outlined.Pin
        ScreenshotCategory.TICKETS -> Icons.Outlined.ConfirmationNumber
        ScreenshotCategory.WIFI_PASSWORDS -> Icons.Outlined.Wifi
        ScreenshotCategory.PRODUCTS -> Icons.Outlined.Inventory2
        ScreenshotCategory.CHATS -> Icons.AutoMirrored.Outlined.Chat
        ScreenshotCategory.DOCUMENTS -> Icons.Outlined.Description
        ScreenshotCategory.RECIPES -> Icons.Outlined.Restaurant
        ScreenshotCategory.PLACES -> Icons.Outlined.Place
        ScreenshotCategory.STUDY -> Icons.Outlined.School
        ScreenshotCategory.CONTACTS -> Icons.Outlined.Contacts
        ScreenshotCategory.GOVERNMENT_IDS -> Icons.Outlined.Badge
        ScreenshotCategory.TRAVEL -> Icons.Outlined.Luggage
        ScreenshotCategory.HEALTH -> Icons.Outlined.FitnessCenter
        ScreenshotCategory.BOOKS -> Icons.Outlined.MenuBook
        ScreenshotCategory.LINKS_ARTICLES -> Icons.Outlined.Newspaper
        ScreenshotCategory.PHOTOS -> Icons.Outlined.Photo
        ScreenshotCategory.PETS_ANIMALS -> Icons.Outlined.Pets
        ScreenshotCategory.VEHICLES -> Icons.Outlined.DirectionsCar
        ScreenshotCategory.FOOD_PHOTOS -> Icons.Outlined.Fastfood
        ScreenshotCategory.NATURE_SCENERY -> Icons.Outlined.Landscape
        ScreenshotCategory.FASHION_OUTFITS -> Icons.Outlined.Checkroom
        ScreenshotCategory.NOTES_PHOTO -> Icons.Outlined.Notes
        ScreenshotCategory.NOT_SORTED -> Icons.Outlined.Password
    }

/**
 * Name of a folder icon, for screen readers.
 *
 * The icon picker's chips carry no visible text, so this is the only thing announced
 * for each one. It used to be the enum constant itself, which read out as "STAR" and
 * "HOME_WORK" and could not be translated.
 */
@get:StringRes
val FolderIcon.labelRes: Int
    get() = when (this) {
        FolderIcon.FOLDER -> R.string.folder_icon_folder
        FolderIcon.STAR -> R.string.folder_icon_star
        FolderIcon.HEART -> R.string.folder_icon_heart
        FolderIcon.WORK -> R.string.folder_icon_work
        FolderIcon.TRAVEL -> R.string.folder_icon_travel
        FolderIcon.MONEY -> R.string.folder_icon_money
        FolderIcon.HOME -> R.string.folder_icon_home
        FolderIcon.SHOPPING -> R.string.folder_icon_shopping
    }

/**
 * Icon for a user-made folder.
 *
 * Folder names are user text and so cannot be string resources; the icon is chosen
 * from a fixed set instead, which keeps it localisation-independent and means a
 * stored value can always be resolved to something drawable.
 */
val FolderIcon.icon: ImageVector
    get() = when (this) {
        FolderIcon.FOLDER -> Icons.Outlined.Folder
        FolderIcon.STAR -> Icons.Outlined.StarBorder
        FolderIcon.HEART -> Icons.Outlined.FavoriteBorder
        FolderIcon.WORK -> Icons.Outlined.Work
        FolderIcon.TRAVEL -> Icons.Outlined.Flight
        FolderIcon.MONEY -> Icons.Outlined.Payments
        FolderIcon.HOME -> Icons.Outlined.HomeWork
        FolderIcon.SHOPPING -> Icons.Outlined.ShoppingBag
    }
