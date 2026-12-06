package app.wishlist.android.feature.edit

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wishlist.android.R
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.WLButton
import app.wishlist.android.designsystem.WLButtonKind
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.WLOnSheet
import app.wishlist.android.designsystem.WLText
import app.wishlist.android.designsystem.WLType
import app.wishlist.android.designsystem.WishlistTokens
import app.wishlist.android.designsystem.overlay.WLMenuAnchor
import app.wishlist.android.designsystem.overlay.wlAnchor
import app.wishlist.android.feature.detail.PhotoPlaceholder
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.domain.PhotoUploadStatus
import coil3.compose.AsyncImage

/** What the photo slot shows over the item's own photo while editing. */
internal enum class PhotoSlotShow { ItemPhoto, Preview, Removed }

/**
 * The draft's photo against the platform pick: a pick (also one still [waiting] — encoding on the device or sent and
 * not yet in the draft) shows its local preview; a removal the placeholder.
 */
internal fun photoSlotShow(photo: PhotoDraft?, waiting: Boolean, hasPreview: Boolean): PhotoSlotShow = when {
    hasPreview && (waiting || photo is PhotoDraft.Picked) -> PhotoSlotShow.Preview
    photo == PhotoDraft.Removed -> PhotoSlotShow.Removed
    else -> PhotoSlotShow.ItemPhoto
}

/** Uploading (PREPARING/UPLOADING or the platform encode), failed, or nothing to say. */
internal enum class PhotoUploadShow { None, Uploading, Failed }

internal fun photoUploadShow(photo: PhotoDraft?, waiting: Boolean): PhotoUploadShow = when {
    waiting -> PhotoUploadShow.Uploading
    photo !is PhotoDraft.Picked -> PhotoUploadShow.None
    photo.status == PhotoUploadStatus.PREPARING || photo.status == PhotoUploadStatus.UPLOADING -> PhotoUploadShow.Uploading
    photo.status == PhotoUploadStatus.FAILED -> PhotoUploadShow.Failed
    else -> PhotoUploadShow.None
}

/**
 * A picked photo still on its way (encoding on the device, sent and not in the draft yet, or PREPARING/UPLOADING):
 * `다시 분석하기` waits (final review I-1), so the Presenter never refuses or leaves behind the photo the user sees.
 */
internal fun photoOnItsWay(photo: PhotoDraft?, waiting: Boolean): Boolean = photoUploadShow(photo, waiting) == PhotoUploadShow.Uploading

/**
 * 편집 중 사진 칸 위에 겹치는 층(사진 칸 노드는 그대로 두어 C5 공유 요소가 바뀌지 않는다): 고른 사진의 기기 미리보기,
 * 뺀 사진의 자리표시, 올리는 중·실패 표시(`다시 시도`·`되돌리기`), 오른쪽 아래 `사진 변경` pill(보드 FProductEdit).
 */
@Composable
internal fun BoxScope.EditPhotoLayer(
    photo: PhotoDraft?,
    pick: PhotoPick,
    enabled: Boolean,
    changeAnchor: WLMenuAnchor,
    onChange: () -> Unit,
    onRetry: () -> Unit,
    onRevert: () -> Unit,
    imagePadding: androidx.compose.ui.unit.Dp = 56.dp,
) {
    val c = LocalWLColors.current
    when (photoSlotShow(photo, pick.waiting, pick.preview != null)) {
        PhotoSlotShow.Preview -> Box(Modifier.fillMaxSize().background(c.card)) {
            PreviewImage(pick.preview, Modifier.fillMaxSize().padding(imagePadding))
        }
        PhotoSlotShow.Removed -> PhotoPlaceholder(Modifier.fillMaxSize())
        PhotoSlotShow.ItemPhoto -> Unit
    }
    when (photoUploadShow(photo, pick.waiting)) {
        PhotoUploadShow.Uploading -> UploadingBadge(Modifier.align(Alignment.TopStart).padding(12.dp))
        PhotoUploadShow.Failed -> FailedPanel(onRetry, onRevert, enabled, Modifier.align(Alignment.TopCenter).padding(12.dp))
        PhotoUploadShow.None -> Unit
    }
    // Not while a pick is on its way: a second pick could land before the first one (review 5b I1).
    if (enabled && !pick.waiting) ChangePill(changeAnchor, onChange, Modifier.align(Alignment.BottomEnd).padding(12.dp))
}

@Composable
internal fun PreviewImage(uri: Uri?, modifier: Modifier) {
    AsyncImage(model = uri, contentDescription = null, modifier = modifier, contentScale = ContentScale.Fit)
}

/** `사진 변경`: 높이 40 pill 반전색, 카메라 18 + 14/500(보드). */
@Composable
private fun ChangePill(anchor: WLMenuAnchor, onClick: () -> Unit, modifier: Modifier) {
    val c = LocalWLColors.current
    Row(
        modifier
            .wlAnchor(anchor)
            .height(40.dp)
            .clip(RoundedCornerShape(WishlistTokens.Radius.pill))
            .background(c.text)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        WLIcon(WLLineIcon.Camera, size = 18.dp, color = c.onInverse)
        WLText(stringResource(R.string.edit_photo_change), WLType.bodyStrong, color = c.onInverse, maxLines = 1)
    }
}

@Composable
private fun UploadingBadge(modifier: Modifier) {
    val c = LocalWLColors.current
    val label = stringResource(R.string.edit_photo_uploading)
    Row(
        modifier
            .clip(RoundedCornerShape(WishlistTokens.Radius.pill))
            .background(c.background)
            .semantics(mergeDescendants = true) { contentDescription = label; liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CircularProgressIndicator(Modifier.size(16.dp), color = c.text, strokeWidth = 2.dp)
        WLText(label, WLType.label.copy(fontSize = 13.sp), color = c.text, maxLines = 1)
    }
}

/** "사진을 올리지 못했어요" + `다시 시도` · `되돌리기`(구현 판단: 고르기 전 사진 상태로). */
@Composable
private fun FailedPanel(onRetry: () -> Unit, onRevert: () -> Unit, enabled: Boolean, modifier: Modifier) {
    val c = LocalWLColors.current
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(WishlistTokens.Radius.m))
            .background(c.sheet)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WLIcon(WLLineIcon.Warning, size = 18.dp, color = WishlistTokens.Danger.surface)
            WLText(stringResource(R.string.edit_photo_failed), WLType.bodyStrong, color = c.text)
        }
        WLOnSheet {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WLButton(stringResource(R.string.edit_photo_revert), WLButtonKind.Secondary, onRevert, Modifier.weight(1f), enabled = enabled)
                WLButton(stringResource(R.string.edit_photo_retry), WLButtonKind.Primary, onRetry, Modifier.weight(1f), enabled = enabled)
            }
        }
    }
}

/**
 * FProductFill 사진 칸: 높이 222(보드 330 − 위 108), 모서리 28, 점선 1.5(`underline`), 가운데 사진 아이콘 + "사진 추가 · 선택" 14.
 * 누르면 [onClick](보기: 편집 시작, 편집: 사진 고르기).
 */
@Composable
internal fun FillPhotoButton(onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    val c = LocalWLColors.current
    Column(
        modifier
            .fillMaxWidth()
            .height(222.dp)
            .clip(RoundedCornerShape(WishlistTokens.Radius.l))
            .editDashed(c.underline, WishlistTokens.Radius.l)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        WLIcon(WLLineIcon.Image, size = 24.dp, color = c.textSecondary)
        WLText(stringResource(R.string.edit_fill_photo), WLType.body, color = c.textSecondary)
    }
}
