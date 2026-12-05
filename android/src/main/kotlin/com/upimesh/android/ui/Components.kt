package com.upimesh.android.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** White rounded card with a soft shadow: the basic building block of every screen. */
@Composable
fun Panel(modifier: Modifier = Modifier, padding: Dp = 16.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .shadow(6.dp, RoundedCornerShape(20.dp), ambientColor = Color(0x14101828), spotColor = Color(0x14101828))
            .clip(RoundedCornerShape(20.dp))
            .background(Color.White)
            .padding(padding),
        content = content,
    )
}

/** Coloured circle with the person's initial. */
@Composable
fun Avatar(vpa: String, name: String? = null, size: Dp = 40.dp) {
    val letter = (name?.takeIf { it.isNotBlank() } ?: vpa).trim().firstOrNull()?.uppercaseChar() ?: '?'
    Box(Modifier.size(size).clip(CircleShape).background(colorFor(vpa)), contentAlignment = Alignment.Center) {
        Text(letter.toString(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.42f).sp)
    }
}

/** Small rounded label: settled / pending / rejected, online / offline. */
@Composable
fun StatusChip(status: String) {
    val (fg, bg, text) = when (status) {
        "SETTLED" -> Triple(Good, GoodBg, "Settled")
        "REJECTED" -> Triple(Bad, BadBg, "Rejected")
        "ONLINE" -> Triple(Good, GoodBg, "● Online")
        "OFFLINE" -> Triple(Color.White, Color(0x33FFFFFF), "✈ Offline")
        else -> Triple(Warn, WarnBg, "Pending")
    }
    Text(
        text,
        color = fg,
        fontSize = 11.5.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 9.dp, vertical = 3.dp),
    )
}

/** Big gradient button used for the main action of a screen. */
@Composable
fun PrimaryButton(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .fillMaxWidth()
            .height(54.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(16.dp))
            .background(BrandGradient)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    }
}

/** Soft secondary button. */
@Composable
fun SoftButton(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, color: Color = Brand, onClick: () -> Unit) {
    Box(
        modifier
            .height(48.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(14.dp))
            .background(if (color == Brand) BrandSoft else color.copy(alpha = 0.1f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = color, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    }
}

/** Round icon with a label under it, like the quick actions in UPI apps. */
@Composable
fun QuickAction(icon: ImageVector, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(52.dp).clip(CircleShape).background(BrandSoft), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = label, tint = Brand)
        }
        Spacer(Modifier.height(6.dp))
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Ink2)
    }
}

/** Screen title row with a back arrow (every screen except Home). */
@Composable
fun ScreenHeader(title: String, subtitle: String? = null, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back", tint = Ink) }
        Column {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelMedium, color = Muted, modifier = modifier.padding(top = 6.dp, bottom = 8.dp))
}

/** Text field in the app's style. */
@Composable
fun Field(
    label: String,
    value: String,
    keyboard: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Brand,
            unfocusedBorderColor = Line,
            focusedLabelColor = Brand,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
        ),
        modifier = modifier.fillMaxWidth(),
    )
}

/** Gently pulsing dot: "listening" / "relaying". */
@Composable
fun PulseDot(color: Color, size: Dp = 10.dp) {
    val t = rememberInfiniteTransition(label = "pulse")
    val a by t.animateFloat(0.35f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "alpha")
    Box(Modifier.size(size).alpha(a).clip(CircleShape).background(color))
}

/** One payment in a list: avatar, who, when, amount, status. */
@Composable
fun PaymentRow(direction: String, counterpartyVpa: String, amount: String, status: String, sub: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(counterpartyVpa, displayName(counterpartyVpa), 42.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                (if (direction == "SENT") "Paid " else "From ") + displayName(counterpartyVpa),
                fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1,
            )
            Text(sub, style = MaterialTheme.typography.bodySmall, maxLines = 1)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                (if (direction == "SENT") "− " else "+ ") + amount,
                fontWeight = FontWeight.Bold, fontSize = 15.sp,
                color = if (direction == "SENT") Ink else Good,
            )
            StatusChip(status)
        }
    }
}

/** "alice@demo" -> "Alice" */
fun displayName(vpa: String): String = vpa.substringBefore('@').replaceFirstChar { it.uppercaseChar() }

/** Thin divider between list rows. */
@Composable
fun RowDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
}

/** Outline chip, e.g. quick amounts. */
@Composable
fun Pill(text: String, selected: Boolean = false, onClick: () -> Unit) {
    Text(
        text,
        fontSize = 13.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (selected) Brand else Ink2,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) BrandSoft else Color(0xFFF1F5F9))
            .border(1.dp, if (selected) Brand else Color.Transparent, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}
