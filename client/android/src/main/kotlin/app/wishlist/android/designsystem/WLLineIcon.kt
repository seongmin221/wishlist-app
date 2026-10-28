package app.wishlist.android.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** SVG 원(circle)을 path 문자열로(호 두 개). */
private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"

/** SVG 둥근 사각형(rect x y width height rx)을 path 문자열로. */
private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float) =
    "M${x + r} ${y}h${w - 2 * r}a$r $r 0 0 1 $r ${r}v${h - 2 * r}a$r $r 0 0 1 ${-r} ${r}h${-(w - 2 * r)}a$r $r 0 0 1 ${-r} ${-r}v${-(h - 2 * r)}a$r $r 0 0 1 $r ${-r}z"

/**
 * 기능 화면(C3 로그인·홈·설정·공유 카드)의 보드 24 격자 선 아이콘(fill 없음, stroke = 글자색). `stroke`는 보드 SVG의
 * stroke-width(24 격자 기준)다. 둥근 끝은 뒤로(디자인 수정 명세 §6)와 점이 있는 경고에만 쓰고 나머지는 SVG 기본값(butt·miter)이다.
 * debug 데모의 `DemoIcon`과 같은 방식이다.
 */
enum class WLLineIcon(private vararg val d: String, val stroke: Float = 1.8f, val round: Boolean = false) {
    Back("M15 5l-7 7 7 7", round = true),
    ChevronRight("M9 5l7 7-7 7"),
    Settings(circle(12f, 12f, 3f), "M12 2v3M12 19v3M2 12h3M19 12h3M4.9 4.9l2.1 2.1M17 17l2.1 2.1M4.9 19.1L7 17M17 7l2.1-2.1"),
    Person(circle(12f, 8f, 4f), "M4 20c1.5-4 4.5-6 8-6s6.5 2 8 6"),
    Clock(circle(12f, 12f, 9f), "M12 7v5l3 2"),
    Sorting("M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.1 2.1M16.3 16.3l2.1 2.1M5.6 18.4l2.1-2.1M16.3 7.7l2.1-2.1", stroke = 2f),
    External("M14 4h6v6M20 4l-9 9M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5"),
    Heart("M12 20s-7-4.5-7-10a4 4 0 0 1 7-2.6A4 4 0 0 1 19 10c0 5.5-7 10-7 10z"),
    Check("M5 12l5 5L20 7"),
    CheckBold("M5 12l5 5L20 7", stroke = 2f),
    ClockBold(circle(12f, 12f, 9f), "M12 7v5l3 2", stroke = 2f),
    CloudOff("M7 18h10a4 4 0 0 0 1.6-.3M20.5 13.5A4 4 0 0 0 17.5 10 6 6 0 0 0 9 5.6M5.7 9.7A4.5 4.5 0 0 0 7 18M3 3l18 18", stroke = 2f),
    Warning("M12 4l9 16H3z", "M12 10v4M12 17h.01", stroke = 2f, round = true),
    More(circle(5f, 12f, 1.5f), circle(12f, 12f, 1.5f), circle(19f, 12f, 1.5f)),
    Trash("M5 7h14M10 7V5h4v2M7 7l1 13h8l1-13"),

    // 원본 링크 웹뷰(FWebView·FWebViewShare·FWebViewExternal, gen_account.py 아이콘).
    Close("M6 6l12 12M18 6L6 18"),
    Lock(rect(5f, 11f, 14f, 9f, 2f), "M8 11V8a4 4 0 0 1 8 0v3"),
    Reload("M20 12a8 8 0 1 1-2.3-5.7M20 4v5h-5"),
    Share("M12 3v12M7 8l5-5 5 5M5 14v5a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-5"),
    Globe(circle(12f, 12f, 9f), "M3 12h18M12 3a14 14 0 0 1 0 18M12 3a14 14 0 0 0 0 18"),
    Copy(rect(8f, 8f, 12f, 12f, 2f), "M16 8V5a1 1 0 0 0-1-1H5a1 1 0 0 0-1 1v10a1 1 0 0 0 1 1h3"),
    Apps(rect(4f, 4f, 7f, 7f, 2f), rect(13f, 4f, 7f, 7f, 2f), rect(4f, 13f, 7f, 7f, 2f), rect(13f, 13f, 7f, 7f, 2f)),
    Phone(rect(7f, 3f, 10f, 18f, 2f), "M11 18h2"),

    // C5 카테고리(gen_category.py·gen_full_home.py 아이콘).
    Pending("M12 4v16M4 12h16M6.3 6.3l11.4 11.4M17.7 6.3L6.3 17.7", stroke = 2f),
    Pen("M4 20h4L19 9l-4-4L4 16z", "M13 7l4 4", stroke = 2f),
    Plus("M12 5v14M5 12h14", stroke = 2f),
    Archive(rect(3f, 4f, 18f, 5f, 1.5f), "M5 9v10a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1V9M10 13h4"),
    Purpose(rect(4f, 8f, 16f, 12f, 3f), "M7 5h10"),
    Music("M9 18V6l10-2v12", circle(7f, 18f, 2f), circle(17f, 16f, 2f)),
    Star("M12 4l2.4 5 5.6.8-4 3.9 1 5.5-5-2.7-5 2.7 1-5.5-4-3.9 5.6-.8z"),
    Book("M5 4h10a3 3 0 0 1 3 3v13H8a3 3 0 0 1-3-3z"),
    Tent("M3 20L12 5l9 15zM12 5v15"),
    Home("M4 11l8-7 8 7v9H4z"),
    Gift(rect(4f, 9f, 16f, 11f, 1f), "M12 9v11M4 13h16M12 9c-2-4-6-3-5 0M12 9c2-4 6-3 5 0"),
    Plane("M3 13l18-7-7 18-3-8z"),

    // C7 연속 처리(FHomeReviewFlow 보류·확정, FHomeFillFlow 대표 이미지).
    ArrowLeft("M19 12H5M11 6l-6 6 6 6"),
    ArrowRight("M5 12h14M13 6l6 6-6 6"),
    Image(rect(3f, 5f, 18f, 14f, 3f), circle(9f, 11f, 2f), "M21 16l-5-5-8 8"),

    // C8 상품 편집(FProductEdit `사진 변경`, FProductDeleteConfirm `?`).
    Camera("M4 8h3l2-3h6l2 3h3v11H4z", circle(12f, 13f, 3.5f)),
    Help(circle(12f, 12f, 9f), "M9.5 9.5a2.5 2.5 0 1 1 3.5 2.3c-.6.3-1 .9-1 1.6v.6M12 17h.01");

    // 처음 그릴 때 만든다(JVM 단위 테스트에서 enum 값만 다룰 때 android Path를 만들지 않는다).
    internal val path by lazy { PathParser().parsePathString(d.joinToString("")).toPath() }
}

/** 선 아이콘 하나를 `size` 크기로 그린다(보드 SVG와 같은 path). 장식용이라 접근성 설명은 부모가 붙인다. */
@Composable
fun WLIcon(icon: WLLineIcon, modifier: Modifier = Modifier, size: Dp = 20.dp, color: Color = LocalWLColors.current.text) {
    Canvas(modifier.size(size)) {
        val k = this.size.width / 24f
        val stroke = if (icon.round) {
            Stroke(width = icon.stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        } else {
            Stroke(width = icon.stroke)
        }
        scale(k, k, pivot = Offset.Zero) { drawPath(icon.path, color, style = stroke) }
    }
}
