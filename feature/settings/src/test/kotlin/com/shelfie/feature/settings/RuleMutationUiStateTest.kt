package com.shelfie.feature.settings

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RuleMutationUiStateTest {

    @Test
    fun `pending and failed edits keep the editor open`() {
        val ruleId = 7L

        assertThat(RuleMutationUiState.Saving(ruleId).isPending).isTrue()
        assertThat(RuleMutationUiState.Saving(ruleId).closesEditDialog(ruleId)).isFalse()
        assertThat(RuleMutationUiState.EditFailed(ruleId).closesEditDialog(ruleId)).isFalse()
        assertThat(RuleMutationUiState.Idle.closesEditDialog(ruleId)).isFalse()
    }

    @Test
    fun `only confirmed success closes the matching editor`() {
        val success = RuleMutationUiState.EditSucceeded(7L)

        assertThat(success.isPending).isFalse()
        assertThat(success.closesEditDialog(7L)).isTrue()
        assertThat(success.closesEditDialog(8L)).isFalse()
    }

    @Test
    fun `delete confirmation stays open until matching success`() {
        val ruleId = 9L

        assertThat(RuleMutationUiState.Deleting(ruleId).isPending).isTrue()
        assertThat(RuleMutationUiState.Deleting(ruleId).closesDeleteDialog(ruleId)).isFalse()
        assertThat(RuleMutationUiState.DeleteFailed(ruleId).closesDeleteDialog(ruleId)).isFalse()
        assertThat(RuleMutationUiState.DeleteSucceeded(ruleId).closesDeleteDialog(ruleId)).isTrue()
    }
}
