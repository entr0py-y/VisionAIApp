package com.visionaid.app.ui.face

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Vibrator
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.visionaid.app.data.face.FaceProfile
import com.visionaid.app.data.face.FaceRecognitionManager
import com.visionaid.app.util.TtsManager
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DangerColor = Color(0xFFF87171)
private val LightMutedText = Color(0xFF8E8E93)
private val SuccessColor = Color(0xFF34D399)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeopleScreen(
    viewModel: PeopleViewModel,
    recognitionManager: FaceRecognitionManager,
    ttsManager: TtsManager,
    vibrator: Vibrator,
    onClose: () -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val profiles by viewModel.profiles.collectAsState()

    var showNameDialog by remember { mutableStateOf(false) }
    var candidateName by remember { mutableStateOf("") }
    var activeEnrollmentName by remember { mutableStateOf<String?>(null) }
    var showVerifyScreen by remember { mutableStateOf(false) }
    var isUploadingPhoto by remember { mutableStateOf(false) }
    var pendingGalleryName by remember { mutableStateOf<String?>(null) }
    var showRemoveStaleDialog by remember { mutableStateOf(false) }

    // Gallery Photo Picker for Single-Photo Upload
    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val name = pendingGalleryName
        if (uri != null && !name.isNullOrBlank()) {
            isUploadingPhoto = true
            coroutineScope.launch {
                try {
                    val stream = context.contentResolver.openInputStream(uri)
                    val bitmap = BitmapFactory.decodeStream(stream)
                    stream?.close()

                    if (bitmap != null) {
                        viewModel.enrollFromPhoto(name, bitmap) { success, msg ->
                            isUploadingPhoto = false
                            pendingGalleryName = null
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    } else {
                        isUploadingPhoto = false
                        pendingGalleryName = null
                        Toast.makeText(context, "Could not open selected image", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    isUploadingPhoto = false
                    pendingGalleryName = null
                    Toast.makeText(context, "Error loading image: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            pendingGalleryName = null
        }
    }

    // If an enrollment is active, show the full-screen CameraX Face Enrollment scanner
    if (activeEnrollmentName != null) {
        FaceEnrollmentScreen(
            personName = activeEnrollmentName!!,
            repository = viewModel.repository,
            recognitionManager = recognitionManager,
            ttsManager = ttsManager,
            vibrator = vibrator,
            onEnrolled = {
                activeEnrollmentName = null
            },
            onDismiss = {
                activeEnrollmentName = null
            }
        )
        return
    }

    // If verification/test scanner is active, show the full-screen FaceVerificationScreen
    if (showVerifyScreen) {
        FaceVerificationScreen(
            repository = viewModel.repository,
            ttsManager = ttsManager,
            vibrator = vibrator,
            onDismiss = {
                showVerifyScreen = false
            }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Screen Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "${profiles.size} of 5 people memorized",
                    fontSize = 14.sp,
                    color = LightMutedText
                )
            }

            // Memory Capacity Badge
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (profiles.size >= 5) DangerColor.copy(alpha = 0.15f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
            ) {
                Text(
                    text = "${profiles.size}/5 Slots",
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = if (profiles.size >= 5) DangerColor else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }

        // Action Buttons Row (Add Person + Verify Face Test)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = {
                    if (profiles.size >= 5) {
                        ttsManager.speak("Memory is full. Delete an existing person to add a new one.")
                    } else {
                        candidateName = ""
                        showNameDialog = true
                    }
                },
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
            ) {
                Icon(Icons.Default.PersonAdd, contentDescription = "Add Person", tint = Color.White)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Add Person",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }

            OutlinedButton(
                onClick = {
                    if (profiles.isEmpty()) {
                        ttsManager.speak("No faces enrolled yet. Add a person first.")
                    } else {
                        showVerifyScreen = true
                    }
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
            ) {
                Icon(Icons.Default.Visibility, contentDescription = "Verify", tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Verify Face",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        // Feature Explanation Card
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Psychology,
                    contentDescription = "AI Memory",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "For best accuracy use 'Scan with Camera': it captures several head angles. A single gallery photo also works.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                    lineHeight = 18.sp
                )
            }
        }

        // Old-scan banner: profiles from an older model can't be matched reliably
        val staleCount = profiles.count { it.needsRescan(viewModel.repository.currentPipelineId) }
        if (staleCount > 0) {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFF9100).copy(alpha = 0.15f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "$staleCount ${if (staleCount == 1) "person was" else "people were"} saved with the old face model and won't be recognized well. Remove and add them again.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        lineHeight = 18.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Button(
                        onClick = { showRemoveStaleDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = DangerColor),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Remove old scans", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (showRemoveStaleDialog) {
            AlertDialog(
                onDismissRequest = { showRemoveStaleDialog = false },
                title = { Text("Remove old scans?") },
                text = { Text("This removes $staleCount ${if (staleCount == 1) "person" else "people"} saved with the old face model. You'll need to add them again with 'Scan with Camera'.") },
                confirmButton = {
                    TextButton(onClick = {
                        showRemoveStaleDialog = false
                        viewModel.removeStaleProfiles()
                    }) { Text("Remove", color = DangerColor) }
                },
                dismissButton = {
                    TextButton(onClick = { showRemoveStaleDialog = false }) { Text("Cancel") }
                }
            )
        }

        // Profiles List or Empty State
        if (profiles.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Default.Face,
                        contentDescription = "Empty",
                        modifier = Modifier.size(64.dp),
                        tint = LightMutedText.copy(alpha = 0.5f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "No Faces Memorized Yet",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Tap 'Add Person' to upload 1 photo from your gallery or scan with camera.",
                        fontSize = 14.sp,
                        color = LightMutedText,
                        lineHeight = 20.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(profiles, key = { it.id }) { profile ->
                    ProfileCard(
                        profile = profile,
                        needsRescan = profile.needsRescan(viewModel.repository.currentPipelineId),
                        onDelete = { viewModel.deleteProfile(profile.id, profile.name) }
                    )
                }
            }
        }
    }

    // Name Prompt Dialog with 1-Photo Upload & Camera Options
    if (showNameDialog) {
        AlertDialog(
            onDismissRequest = { if (!isUploadingPhoto) showNameDialog = false },
            title = {
                Text("Add New Person", fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        "Enter the person's name (e.g. Aditya, Mom). You only need 1 photo.",
                        fontSize = 14.sp,
                        color = LightMutedText
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    OutlinedTextField(
                        value = candidateName,
                        onValueChange = { candidateName = it },
                        label = { Text("Person's Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isUploadingPhoto
                    )
                    Spacer(modifier = Modifier.height(20.dp))

                    if (isUploadingPhoto) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(vertical = 8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text("Analyzing face and extracting features...", fontSize = 13.sp)
                        }
                    } else {
                        // Option 1: Upload Photo from Gallery
                        Button(
                            onClick = {
                                if (candidateName.isNotBlank()) {
                                    pendingGalleryName = candidateName.trim()
                                    galleryLauncher.launch("image/*")
                                }
                            },
                            enabled = candidateName.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Upload 1 Photo from Gallery")
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Option 2: Scan with Camera
                        OutlinedButton(
                            onClick = {
                                if (candidateName.isNotBlank()) {
                                    val name = candidateName.trim()
                                    showNameDialog = false
                                    activeEnrollmentName = name
                                }
                            },
                            enabled = candidateName.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Scan with Camera")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showNameDialog = false },
                    enabled = !isUploadingPhoto
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun ProfileCard(profile: FaceProfile, needsRescan: Boolean = false, onDelete: () -> Unit) {
    val bitmap = remember(profile.photoBase64) {
        profile.photoBase64?.let {
            try {
                val bytes = Base64.decode(it, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (e: Exception) {
                null
            }
        }
    }

    val dateFormatted = remember(profile.enrolledAt) {
        val sdf = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
        sdf.format(Date(profile.enrolledAt))
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // weight(1f) keeps long text from pushing the delete button off the card
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                // Avatar Thumbnail or Fallback Icon
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = profile.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.Person,
                            contentDescription = profile.name,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column {
                    Text(
                        text = profile.name,
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Enrolled $dateFormatted",
                        fontSize = 13.sp,
                        color = LightMutedText
                    )
                    if (needsRescan) {
                        Text(
                            text = "Old scan: remove and add again for better accuracy",
                            fontSize = 12.sp,
                            color = Color(0xFFFF9100)
                        )
                    }
                }
            }

            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Default.DeleteOutline,
                    contentDescription = "Delete",
                    tint = DangerColor.copy(alpha = 0.8f)
                )
            }
        }
    }
}
