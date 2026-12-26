package com.hongguotv.nativeapp.ui

import com.hongguotv.core.CalendarItem
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.components.isReservable
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日历/新剧预约海报的「可预约」判定。
 *
 * 这个判据同时决定两件事：右上角状态 chip 的文案，以及确定键点下去是弹预约确认框还是进详情。
 * 两边一旦不一致，就会出现「写着立即预约、点进去却是详情」或者「写着待上线、弹出一个必然失败的确认框」。
 */
class ReservePosterTest {

    private fun item(
        online: Boolean = false,
        subscribed: Boolean = false,
        reservationId: String = "",
    ) = CalendarItem(
        series = Series(id = "123", title = "示例剧"),
        online = online,
        publishAt = 0L,
        reservationId = reservationId,
        subscribed = subscribed,
    )

    @Test
    fun notOnlineWithVoucherIsReservable() {
        assertTrue(item(reservationId = "90001").isReservable())
    }

    @Test
    fun missingVoucherStillReservableLocally() {
        // 支持本机预约后，没有官方 item_id 也能走本机预约（登录且有凭证时才优先云端），未上线即可约。
        assertTrue(item(reservationId = "").isReservable())
        assertTrue(item(reservationId = "   ").isReservable())
    }

    @Test
    fun onlineItemIsNotReservable() {
        // 已经能看了，再显示「立即预约」是误导；这里进详情。
        assertFalse(item(online = true, reservationId = "90001").isReservable())
    }

    @Test
    fun subscribedItemStaysReservableForCancel() {
        // 已预约的剧点开要能取消，仍然走确认框（主按钮变「取消预约」）。
        assertTrue(item(subscribed = true, reservationId = "90001").isReservable())
    }
}
