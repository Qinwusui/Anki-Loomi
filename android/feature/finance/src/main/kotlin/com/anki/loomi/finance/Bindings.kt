package com.anki.loomi.finance

import com.anki.loomi.model.*
import com.anki.loomi.sync.ForegroundPlace
import com.anki.loomi.sync.ChatBills
import java.time.Clock
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
/** 注册本模块的构造器及作用域。 */
class FinanceBindings : KoinModuleProvider {
    override val bindings: Module = module {
        single<ChatBills> { ChatBillAdapter }
        single { PlaceRepository(LocalPlaceStore(get(), get(), ForegroundPlace(get()))) }
        viewModel { HeatModel(get(), LocalBudgetStore(get()), get(), Clock.systemDefaultZone()) }
        single { JarRepository(LocalJarStore(get(), get())) }
        viewModel { JarModel(get(), get(), Clock.systemDefaultZone()) }
        single { AssetRepository(LocalAssetStore(get(), get())) }
        viewModel { AssetModel(get(), get(), Clock.systemDefaultZone()) }
        single { CycleRepository(LocalCycleStore(get(), get())) { Clock.systemDefaultZone() } }
        viewModel { CycleModel(get(), get()) }
        viewModel { BudgetModel(LocalBudgetStore(get()), get(), Clock.systemDefaultZone()) }
        viewModel { CheckoutModel(get(), get(), get(), get(), Clock.systemDefaultZone()) }
        viewModel { BillImportModel(get(), get(), get(), get()) }
        viewModel { AnalysisModel(get(), get(), LocalBudgetStore(get())) { Clock.systemDefaultZone() } }
        viewModel { FinanceViewModel(get(), get(), get(), get()) }
    }
}
