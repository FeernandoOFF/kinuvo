package kinuvo.ui

import de.infix.testBalloon.framework.core.TestSession
import de.infix.testBalloon.framework.core.aroundAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class UiTestSession : TestSession(testConfig = DefaultConfiguration.aroundAll { run ->
    Dispatchers.setMain(Dispatchers.Swing)
    run()
})
