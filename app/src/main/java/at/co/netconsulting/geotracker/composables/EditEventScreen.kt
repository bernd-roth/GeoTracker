package at.co.netconsulting.geotracker.composables

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import at.co.netconsulting.geotracker.data.SportCatalog
import at.co.netconsulting.geotracker.domain.FitnessTrackerDatabase
import at.co.netconsulting.geotracker.viewmodel.SimpleEditEventViewModel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditEventScreen(
    eventId: Int,
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val editEventViewModel = remember {
        SimpleEditEventViewModel(FitnessTrackerDatabase.getInstance(context), context)
    }
    val snackbarHostState = remember { SnackbarHostState() }

    // State to track if date picker should be shown
    var showDatePicker by remember { mutableStateOf(false) }

    // Guard to ensure we never call onNavigateBack() more than once
    var hasNavigated by remember { mutableStateOf(false) }
    val navigateBack = {
        if (!hasNavigated) {
            hasNavigated = true
            onNavigateBack()
        }
    }

    // Load event data
    LaunchedEffect(eventId) {
        editEventViewModel.loadEvent(eventId)
    }

    // Get the current state
    val eventState by editEventViewModel.eventState.collectAsState()
    val isLoading by editEventViewModel.isLoading.collectAsState()
    val saveSuccess by editEventViewModel.saveSuccess.collectAsState()
    val syncStatus by editEventViewModel.syncStatus.collectAsState()

    // Handle sync status feedback
    LaunchedEffect(syncStatus) {
        when (val status = syncStatus) {
            is SimpleEditEventViewModel.SyncStatus.Success -> {
                snackbarHostState.showSnackbar(status.message)
                editEventViewModel.resetSyncStatus()
            }
            is SimpleEditEventViewModel.SyncStatus.Error -> {
                snackbarHostState.showSnackbar(status.message)
                editEventViewModel.resetSyncStatus()
            }
            else -> {}
        }
    }

    // Handle navigation after save (only after sync completes)
    LaunchedEffect(saveSuccess, syncStatus) {
        if (saveSuccess && syncStatus !is SimpleEditEventViewModel.SyncStatus.Syncing) {
            navigateBack()
        }
    }

    // Date picker
    if (showDatePicker) {
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = try {
                val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                sdf.parse(eventState.eventDate)?.time
            } catch (e: Exception) {
                System.currentTimeMillis()
            }
        )

        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let { dateMillis ->
                        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                        val formattedDate = sdf.format(Date(dateMillis))
                        editEventViewModel.updateEventField("date", formattedDate)
                    }
                    showDatePicker = false
                }) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("Cancel")
                }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }

    val isSyncing = syncStatus is SimpleEditEventViewModel.SyncStatus.Syncing
    val canSave = !isLoading && !isSyncing

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Edit Event") },
                navigationIcon = {
                    IconButton(onClick = navigateBack, enabled = !isSyncing) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            coroutineScope.launch {
                                editEventViewModel.saveEvent()
                            }
                        },
                        enabled = canSave
                    ) {
                        Icon(Icons.Default.AddCircle, contentDescription = "Save")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .consumeWindowInsets(paddingValues)
                .imePadding()
        ) {
            if (isLoading && !isSyncing) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Basic Event Information Card
                    Card(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Text(
                                text = "Event Details",
                                style = MaterialTheme.typography.titleMedium
                            )

                            // Event Name
                            OutlinedTextField(
                                value = eventState.eventName,
                                onValueChange = { editEventViewModel.updateEventField("name", it) },
                                label = { Text("Event Name") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )

                            StageGroupFields(
                                groupName = eventState.stageGroupName,
                                stageOrder = eventState.stageOrder,
                                onGroupNameChange = { editEventViewModel.updateEventField("stageGroup", it) },
                                onStageOrderChange = { editEventViewModel.updateEventField("stageOrder", it) }
                            )

                            // Event Date with picker button
                            OutlinedTextField(
                                value = eventState.eventDate,
                                onValueChange = { editEventViewModel.updateEventField("date", it) },
                                label = { Text("Event Date") },
                                modifier = Modifier.fillMaxWidth(),
                                trailingIcon = {
                                    IconButton(onClick = { showDatePicker = true }) {
                                        Icon(Icons.Default.DateRange, contentDescription = "Select Date")
                                    }
                                },
                                readOnly = true // Make field read-only since we use the date picker
                            )

                            // Structured sport metadata
                            SportFamilyDropdown(
                                value = eventState.sportFamily,
                                onValueChange = { editEventViewModel.updateEventField("sportFamily", it) }
                            )

                            OutlinedTextField(
                                value = eventState.discipline,
                                onValueChange = { editEventViewModel.updateEventField("discipline", it) },
                                label = { Text("Discipline (optional)") },
                                supportingText = { Text("For example: Road Running or Trail Running") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )

                            OutlinedTextField(
                                value = eventState.eventFormat,
                                onValueChange = { editEventViewModel.updateEventField("eventFormat", it) },
                                label = { Text("Event format (optional)") },
                                supportingText = { Text("For example: Half marathon, 24 h, or 6 days") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )

                            // Comment
                            OutlinedTextField(
                                value = eventState.comment,
                                onValueChange = { editEventViewModel.updateEventField("comment", it) },
                                label = { Text("Comment") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2
                            )

                            // Clothing
                            OutlinedTextField(
                                value = eventState.clothing,
                                onValueChange = { editEventViewModel.updateEventField("clothing", it) },
                                label = { Text("Clothing") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                        }
                    }

                    // Syncing indicator
                    if (isSyncing) {
                        Card(
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "Syncing with server...",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                )
                            }
                        }
                    }

                    // Save Button at the bottom
                    Button(
                        onClick = {
                            coroutineScope.launch {
                                editEventViewModel.saveEvent()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        enabled = canSave
                    ) {
                        if (isLoading || isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Text("SAVE CHANGES")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SportFamilyDropdown(value: String, onValueChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it }
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text("Sport family") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(),
            singleLine = true
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            SportCatalog.families.forEach { family ->
                DropdownMenuItem(
                    text = { Text(family.name) },
                    onClick = {
                        onValueChange(family.name)
                        expanded = false
                    }
                )
            }
        }
    }
}
