package app.flicky.ui.components.global

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.WindowInsets


@Composable
fun MyScreenScaffold(
    title: String,
    navigationIcon: @Composable (() -> Unit)? = null,
    actions: @Composable (RowScope.() -> Unit) = {},
    content: @Composable (PaddingValues) -> Unit
) {
    Scaffold(
        topBar = {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = colorScheme.surfaceContainerLow
            ) {
                TopAppBar(
                    title = {
                        Text(
                            title,
                            color = colorScheme.onSurface,
                            maxLines = 1
                        )
                    },
                    navigationIcon = { navigationIcon?.invoke() },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = colorScheme.surfaceContainerLow,
                        titleContentColor = colorScheme.onSurface
                    ),
                    actions = actions,
                    windowInsets = WindowInsets(0)
                )
            }
        }
    ) { paddingValues ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .consumeWindowInsets(paddingValues),
            color = colorScheme.background
        ) {
            content(paddingValues)
        }
    }
}


