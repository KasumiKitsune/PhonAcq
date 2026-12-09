@file:Suppress("PackageDirectoryMismatch")

package androidx.lifecycle

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicBoolean

open class ViewModel {
    internal val internalScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cleared = AtomicBoolean(false)

    protected open fun onCleared() {}

    internal fun clear() {
        if (!cleared.compareAndSet(false, true)) return
        internalScope.cancel()
        onCleared()
    }
}

val ViewModel.viewModelScope: CoroutineScope
    get() = this.internalScope

open class AndroidViewModel(val application: Application) : ViewModel()

class ViewModelProvider {
    interface Factory {
        fun <T : ViewModel> create(modelClass: Class<T>): T
    }
}
