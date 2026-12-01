package com.lexiread

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeContent
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.lexiread.presentation.details.BookDetailsScreen
import com.lexiread.presentation.details.BookDetailsViewModel
import com.lexiread.presentation.di.AppContainer
import com.lexiread.presentation.home.HomeScreen
import com.lexiread.presentation.home.HomeViewModel
import com.lexiread.presentation.library.LibraryScreen
import com.lexiread.presentation.library.LibraryViewModel
import com.lexiread.presentation.navigation.Screen
import com.lexiread.presentation.navigation.bottomNavItems
import com.lexiread.presentation.reader.ReaderScreen
import com.lexiread.presentation.reader.ReaderViewModel
import com.lexiread.presentation.catalog.CatalogScreen
import com.lexiread.presentation.catalog.CatalogViewModel
import com.lexiread.presentation.settings.SettingsScreen
import com.lexiread.presentation.settings.SettingsViewModel
import com.lexiread.ui.theme.LexiReadTheme

class MainActivity : ComponentActivity() {

  private lateinit var container: AppContainer
  var onVolumeKeyEvent: ((Int) -> Boolean)? = null
  private var volumeKeyConsumed = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    // enableEdgeToEdge() turns nav-bar contrast enforcement ON, which makes the
    // system paint a translucent scrim over the three-button navigation bar and
    // breaks the NavigationBar surface extending to the bottom edge.
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
      window.isNavigationBarContrastEnforced = false
    }
    container = (application as LexiReadApp).container

    setContent {
      val readerSettings by container.userPreferencesManager.readerSettings.collectAsStateWithLifecycle(initialValue = com.lexiread.domain.model.ReaderSettings())

      LexiReadTheme(readerTheme = readerSettings.theme) {
        LexiReadApp(container = container, onSetVolumeKeyListener = { listener ->
            onVolumeKeyEvent = listener
        })
      }
    }
  }

  override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
    if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
      if (onVolumeKeyEvent?.invoke(keyCode) == true) {
        volumeKeyConsumed = true
        return true
      }
    }
    return super.onKeyDown(keyCode, event)
  }

  override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent?): Boolean {
    if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
      if (volumeKeyConsumed) {
        volumeKeyConsumed = false
        return true
      }
    }
    return super.onKeyUp(keyCode, event)
  }

  override fun onDestroy() {
    // Release the TextToSpeech engine binding instead of leaking it for the
    // lifetime of the process.
    if (::container.isInitialized) {
      runCatching { container.ttsHelper.shutdown() }
    }
    super.onDestroy()
  }
}

@Composable
fun LexiReadApp(container: AppContainer, onSetVolumeKeyListener: (((Int) -> Boolean)?) -> Unit) {
  val navController = rememberNavController()
  val navBackStackEntry by navController.currentBackStackEntryAsState()
  val currentRoute = navBackStackEntry?.destination?.route

  val showBottomBar = bottomNavItems.any { it.route == currentRoute }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    // Default `systemBars` covers status + navigation + caption bars but NOT the
    // display cutout, so in landscape on a notched device the page text ran under
    // the notch. `safeContent` is exactly systemBars + displayCutout.
    //
    // Deliberately not `safeDrawing`: that also folds the IME into innerPadding,
    // which would make SettingsScreen's `imePadding()` double-count the keyboard.
    contentWindowInsets = WindowInsets.safeContent,
    bottomBar = {
      if (showBottomBar) {
        NavigationBar {
          bottomNavItems.forEach { item ->
            val selected = currentRoute == item.route
            NavigationBarItem(
              selected = selected,
              onClick = {
                navController.navigate(item.route) {
                  popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                  }
                  launchSingleTop = true
                  restoreState = true
                }
              },
              icon = {
                Icon(
                  imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                  contentDescription = item.title
                )
              },
              label = {
                Text(
                  text = item.title,
                  maxLines = 1,
                  overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                  style = MaterialTheme.typography.labelSmall
                )
              }
            )
          }
        }
      }
    }
  ) { innerPadding ->
    NavHost(
      navController = navController,
      startDestination = Screen.Home.route,
      // `padding` alone only moves the content: it does not tell the descendants
      // that the insets are already handled. BookDetailsScreen builds its own
      // Scaffold with a TopAppBar, and that nested Scaffold then applied the
      // status-bar inset a second time — a visible empty band above its app bar.
      // Consuming the insets makes the nested Scaffold see zero remaining inset.
      modifier = Modifier
        .padding(innerPadding)
        .consumeWindowInsets(innerPadding)
    ) {
      composable(Screen.Home.route) {
        val homeViewModel: HomeViewModel = viewModel(
          factory = HomeViewModel.Factory(container.bookRepository)
        )
        HomeScreen(
          viewModel = homeViewModel,
          onBookClick = { bookId -> navController.navigate(Screen.BookDetails.createRoute(bookId)) },
          onReadClick = { bookId -> navController.navigate(Screen.Reader.createRoute(bookId)) },
          onSearchClick = {
            navController.navigate(Screen.Search.route) {
              popUpTo(navController.graph.findStartDestination().id) { saveState = true }
              launchSingleTop = true
              restoreState = true
            }
          }
        )
      }

      composable(Screen.Library.route) {
        val libraryViewModel: LibraryViewModel = viewModel(
          factory = LibraryViewModel.Factory(container.bookRepository, container.bookImporter)
        )
        LibraryScreen(
          viewModel = libraryViewModel,
          onBookClick = { bookId -> navController.navigate(Screen.BookDetails.createRoute(bookId)) },
          onReadClick = { bookId -> navController.navigate(Screen.Reader.createRoute(bookId)) }
        )
      }

      composable(Screen.Search.route) {
        val catalogViewModel: CatalogViewModel = viewModel(
          factory = CatalogViewModel.Factory(
            searchBooks = container.searchBooksUseCase,
            getPopularBooks = container.getPopularBooksUseCase,
            getBooksByCategory = container.getBooksByCategoryUseCase,
            openBookForReading = container.openBookForReadingUseCase,
            bookRepository = container.bookRepository
          )
        )
        CatalogScreen(
          viewModel = catalogViewModel,
          onBookClick = { bookId -> navController.navigate(Screen.BookDetails.createRoute(bookId)) },
          onReadClick = { bookId -> navController.navigate(Screen.Reader.createRoute(bookId)) }
        )
      }

      composable(Screen.Settings.route) {
        val settingsViewModel: SettingsViewModel = viewModel(
          factory = SettingsViewModel.Factory(container.userPreferencesManager)
        )
        SettingsScreen(viewModel = settingsViewModel)
      }

      composable(
        route = Screen.BookDetails.route,
        arguments = listOf(navArgument("bookId") { type = NavType.StringType })
      ) { backStackEntry ->
        val bookId = backStackEntry.arguments?.getString("bookId") ?: ""
        val detailsViewModel: BookDetailsViewModel = viewModel(
          factory = BookDetailsViewModel.Factory(bookId, container.bookRepository)
        )
        BookDetailsScreen(
          viewModel = detailsViewModel,
          onBackClick = { navController.popBackStack() },
          onReadClick = { id -> navController.navigate(Screen.Reader.createRoute(id)) }
        )
      }

      composable(
        route = Screen.Reader.route,
        arguments = listOf(navArgument("bookId") { type = NavType.StringType })
      ) { backStackEntry ->
        val bookId = backStackEntry.arguments?.getString("bookId") ?: ""
        val readerViewModel: ReaderViewModel = viewModel(
          factory = ReaderViewModel.Factory(
            bookId = bookId,
            bookRepository = container.bookRepository,
            dictionaryRepository = container.dictionaryRepository,
            translationRepository = container.translationRepository,
            aiRepository = container.aiRepository,
            preferencesManager = container.userPreferencesManager,
            ttsHelper = container.ttsHelper,
            bookImporter = container.bookImporter,
            paginationEngine = container.paginationEngine
          )
        )

        androidx.compose.runtime.DisposableEffect(readerViewModel) {
          onSetVolumeKeyListener { keyCode -> readerViewModel.onVolumeKeyEvent(keyCode) }
          onDispose { onSetVolumeKeyListener(null) }
        }

        ReaderScreen(
          viewModel = readerViewModel,
          onBackClick = { navController.popBackStack() }
        )
      }
    }
  }
}

