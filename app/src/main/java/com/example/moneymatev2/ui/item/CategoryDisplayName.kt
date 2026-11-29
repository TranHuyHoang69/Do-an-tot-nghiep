package com.example.moneymatev2.ui.item

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.example.moneymatev2.R
import com.example.moneymatev2.data.local.CategoryStableId
import com.example.moneymatev2.data.local.ProtectedDefaultCategory
import com.example.moneymatev2.domain.model.CategoryModel

/** Translate only untouched default names. Custom category names stay exactly as stored. */
@Composable
fun categoryDisplayName(category: CategoryModel): String {
    val nameId = defaultCategoryNameResId(category) ?: return category.name
    return stringResource(nameId)
}

internal fun defaultCategoryNameResId(category: CategoryModel): Int? {
    // Older cloud documents can lack isDefault. The exact protected stable ID and
    // an untouched technical name still identify a built-in row safely for display.
    val legacyDefaultKey = category.stableId in ProtectedDefaultCategory.stableIds &&
        category.name == category.stableId
    if ((!category.isDefault && !legacyDefaultKey) || !usesDefaultName(category)) return null
    return when (category.stableId) {
        CategoryStableId.SPEND_FOOD -> R.string.statistics_default_food
        CategoryStableId.SPEND_SHOPPING -> R.string.statistics_default_shopping
        CategoryStableId.SPEND_HEALTH -> R.string.statistics_default_health
        CategoryStableId.SPEND_TRANSPORT -> R.string.statistics_default_transport
        CategoryStableId.SPEND_GIFT -> R.string.statistics_default_gift
        CategoryStableId.SPEND_ENTERTAINMENT -> R.string.statistics_default_entertainment
        CategoryStableId.SPEND_OTHER -> R.string.statistics_default_other
        CategoryStableId.INCOME_SALARY -> R.string.statistics_default_salary
        // An unknown default key has no trustworthy localized name. Show a neutral
        // label only when the stored name is the key itself; preserve real names.
        else -> if (category.name == category.stableId) R.string.recurring_unknown_category else null
    }
}

internal fun usesDefaultName(category: CategoryModel): Boolean {
    val stableId = category.stableId ?: return false
    if (category.name == stableId) return true
    // Earlier builds stored these translated labels directly in some default rows.
    return category.name in when (stableId) {
        CategoryStableId.SPEND_FOOD -> setOf("Ăn uống", "Food")
        CategoryStableId.SPEND_SHOPPING -> setOf("Mua sắm", "Shopping")
        CategoryStableId.SPEND_TRANSPORT -> setOf("Di chuyển", "Transport")
        CategoryStableId.INCOME_SALARY -> setOf("Lương", "Salary")
        else -> emptySet()
    }
}
