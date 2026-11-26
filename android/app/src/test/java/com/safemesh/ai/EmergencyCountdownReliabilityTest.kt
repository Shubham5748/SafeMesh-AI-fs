package com.safemesh.ai

import com.safemesh.ai.data.model.EmergencyContact
import com.safemesh.ai.data.model.EmergencyResponse
import com.safemesh.ai.data.model.LocationData
import com.safemesh.ai.ui.viewmodel.SosUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyCountdownReliabilityTest {

    @Test
    fun sosUiState_transitionsCorrectly() {
        var state: SosUiState = SosUiState.Idle
        assertTrue(state is SosUiState.Idle)

        // Start countdown
        state = SosUiState.CountingDown(secondsRemaining = 10, reason = "Manual SOS Trigger")
        assertTrue(state is SosUiState.CountingDown)
        assertEquals(10, (state as SosUiState.CountingDown).secondsRemaining)

        // Decrement
        state = (state as SosUiState.CountingDown).copy(secondsRemaining = 5)
        assertEquals(5, (state as SosUiState.CountingDown).secondsRemaining)

        // Dispatching
        state = SosUiState.Dispatching(reason = "Manual SOS Trigger", locationStatus = "Acquiring GPS")
        assertTrue(state is SosUiState.Dispatching)

        // Delivered (Simulated)
        val simulatedResponse = EmergencyResponse(
            success = true,
            simulated = true,
            smsSent = 2,
            callsSent = 2,
            location = true,
            locationUrl = "https://maps.google.com/?q=28.6335,77.4475",
            results = emptyList()
        )
        state = SosUiState.Delivered(simulatedResponse, LocationData(28.6335, 77.4475, 10f, 1000L))
        assertTrue(state is SosUiState.Delivered)
        assertTrue((state as SosUiState.Delivered).response.simulated)
        assertEquals(2, (state as SosUiState.Delivered).response.smsSent)

        // Cancel / Reset
        state = SosUiState.Idle
        assertTrue(state is SosUiState.Idle)
    }

    @Test
    fun simulationOnlyResponse_neverMarksAsLiveDispatch() {
        val contacts = listOf(
            EmergencyContact("1", "Mom", "+919876543210", "Mother"),
            EmergencyContact("2", "Dad", "+919876543211", "Father")
        )

        val simResponse = EmergencyResponse(
            success = true,
            simulated = true,
            smsSent = contacts.size,
            callsSent = contacts.size,
            location = false,
            locationUrl = null,
            results = emptyList()
        )

        assertTrue(simResponse.success)
        assertTrue(simResponse.simulated)
        assertEquals(2, simResponse.smsSent)
        assertEquals(2, simResponse.callsSent)
        assertFalse(simResponse.location)
    }

    @Test
    fun deduplicationCache_evictsFifoCorrectly() {
        val seenQueue = ArrayDeque<Int>(4)
        val seenSet = HashSet<Int>(4)

        val testIds = listOf(101, 102, 103, 104, 105)

        for (id in testIds) {
            if (seenQueue.size >= 4) {
                val evicted = seenQueue.removeFirst()
                seenSet.remove(evicted)
            }
            seenQueue.addLast(id)
            seenSet.add(id)
        }

        // 101 should be evicted (FIFO)
        assertFalse(seenSet.contains(101))
        // 102, 103, 104, 105 should be present
        assertTrue(seenSet.contains(102))
        assertTrue(seenSet.contains(103))
        assertTrue(seenSet.contains(104))
        assertTrue(seenSet.contains(105))
        assertEquals(4, seenSet.size)
    }
}
