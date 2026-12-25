package fieldvoice.capture.sdk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import fieldvoice.capture.sdk.runtime.TrailControl
import fieldvoice.context.sensors.location.LocationTrailSource
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.TrailPoint
import java.util.concurrent.Executor

/** [TrailControl] over fused location ([LocationTrailSource], T1.5), inside the location FGS. */
internal class AndroidTrailControl(
    private val context: Context,
    override val trail: LocationTrail,
    clock: MonoClock,
    executor: Executor,
    onPoint: (TrailPoint) -> Unit,
) : TrailControl {
    private val source = LocationTrailSource(context, trail, clock, executor, onPoint)

    private fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    override val permission: String
        get() = when {
            granted(Manifest.permission.ACCESS_FINE_LOCATION) -> "fine"
            granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> "coarse"
            else -> "none"
        }

    override fun start(mode: LocationMode): Boolean = source.start(mode)
    override fun setMode(mode: LocationMode) = source.setMode(mode)
    override fun stop() = source.stop()
}
