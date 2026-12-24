package com.anki.loomi.datastore

import com.anki.loomi.model.*
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
/** 注册本模块的构造器及作用域。 */
class DatastoreBindings : KoinModuleProvider {
    override val bindings: Module = module {
        single { SecureStore(get()) }
        single<Vault> { get<SecureStore>() }
        single<PreferencesStore> { get<SecureStore>() }
        single<FestivalStore> { get<SecureStore>() }
    }
}
