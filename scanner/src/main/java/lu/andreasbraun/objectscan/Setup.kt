package lu.andreasbraun.objectscan

import lu.andreasbraun.lensprobe.Facing
import lu.andreasbraun.lensprobe.Lens
import lu.andreasbraun.lensprobe.Px
import lu.andreasbraun.lensprobe.equivalentMm
import lu.andreasbraun.lensprobe.largest

/** A lens for the shape plus the ultrawide, both inside one logical camera so that they run together. */
class LensSetup(val cameraId: String, val detail: Lens, val detailId: String, val wide: Lens, val wideId: String) {
    val detailSize: Px = largest(detail.info.yuvSizes)!!
    val wideSize: Px = largest(wide.info.yuvSizes)!!

    /** Focal length in pixels of the detail lens. */
    val focalPx: Double
        get() = detail.info.intrinsics?.firstOrNull()?.takeIf { it > 0 }?.toDouble()
            ?: ((detail.info.focalMm ?: 6f).toDouble() / (detail.info.sensorWidthMm ?: 9f) * detailSize.w)
}

/** All usable setups, the main lens first. The long tele lens focuses too far away to scan with. */
fun findSetups(lenses: List<Lens>): List<LensSetup> {
    val rear = lenses.filter { it.info.facing == Facing.BACK && it.info.yuvSizes.isNotEmpty() && it.info.equivalentMm() != null }
    val wide = rear.minByOrNull { it.info.equivalentMm()!! } ?: return emptyList()
    return rear.filter { it.key != wide.key && it.info.equivalentMm()!! < 90 }
        .sortedBy { it.info.equivalentMm() }
        .mapNotNull { d ->
            d.routes.filter { it.physicalId != null && !it.hidden }.firstNotNullOfOrNull { rd ->
                wide.routes.firstOrNull { it.physicalId != null && it.deviceId == rd.deviceId }
                    ?.let { rw -> LensSetup(rd.deviceId, d, rd.physicalId!!, wide, rw.physicalId!!) }
            }
        }
}
