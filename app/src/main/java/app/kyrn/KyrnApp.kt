package app.kyrn

import android.app.Application
import app.kyrn.feed.CrashReporter
import app.kyrn.feed.FeedAccount
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.net.RouteController
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.OnlineDmService
import app.kyrn.service.LinkServiceHolder
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ContactStore
import app.kyrn.ui.theme.KyrnThemeStore

class KyrnApp : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching { CrashReporter.install(this) }
        runCatching { RouteController.init(this) }
        runCatching { KaspaPreferenceManager.init(this) }
        runCatching { KyrnThemeStore.init(this) }
        runCatching { ContactStore.initialize(this) { LinkServiceHolder.tryGetLinkController() } }
        runCatching { ChatStateHub.initializeConversationPersistence(this) }
        runCatching { FeedAccount.ensureInit(this) }
        runCatching { AccountAliasRegistry.initialize(this) }
        runCatching { OnlineDmService.initialize(this) }
    }
}
