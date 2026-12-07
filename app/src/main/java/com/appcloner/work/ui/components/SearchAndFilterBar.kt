package com.appcloner.work.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.appcloner.work.ui.state.ClonedAppFilter
import com.appcloner.work.ui.state.DashboardTab
import com.appcloner.work.ui.state.MainAppFilter

@Composable
fun SearchAndFilterBar(
    selectedTab: DashboardTab,
    searchQuery: String,
    mainFilter: MainAppFilter,
    clonedFilter: ClonedAppFilter,
    includeSystemApps: Boolean,
    onSearchQueryChange: (String) -> Unit,
    onMainFilterChange: (MainAppFilter) -> Unit,
    onClonedFilterChange: (ClonedAppFilter) -> Unit,
    onToggleIncludeSystemApps: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(
                    text = "Search apps by name or package...",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Clear search",
                        )
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            ),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (selectedTab) {
                DashboardTab.MAIN_APPS -> {
                    FilterChip(
                        selected = mainFilter == MainAppFilter.ALL,
                        onClick = { onMainFilterChange(MainAppFilter.ALL) },
                        label = { Text("All") },
                    )
                    FilterChip(
                        selected = mainFilter == MainAppFilter.NOT_CLONED,
                        onClick = { onMainFilterChange(MainAppFilter.NOT_CLONED) },
                        label = { Text("Not Cloned") },
                    )
                    FilterChip(
                        selected = mainFilter == MainAppFilter.CLONED,
                        onClick = { onMainFilterChange(MainAppFilter.CLONED) },
                        label = { Text("Has Clones") },
                    )
                    FilterChip(
                        selected = includeSystemApps,
                        onClick = onToggleIncludeSystemApps,
                        label = { Text("Include System") },
                    )
                }

                DashboardTab.CLONED_APPS -> {
                    FilterChip(
                        selected = clonedFilter == ClonedAppFilter.ALL,
                        onClick = { onClonedFilterChange(ClonedAppFilter.ALL) },
                        label = { Text("All Clones") },
                    )
                    FilterChip(
                        selected = clonedFilter == ClonedAppFilter.IP_ENABLED,
                        onClick = { onClonedFilterChange(ClonedAppFilter.IP_ENABLED) },
                        label = { Text("IP Protected") },
                    )
                }
            }
        }
    }
}
