package com.midive.agent.data

import kotlinx.serialization.Serializable

@Serializable
enum class TaskStatus {
    ACTIVE,
    PAUSED,
    WAITING_USER,
    DONE,
    FAILED,
    CANCELLED
}

@Serializable
enum class UtteranceIntent {
    NEW_TASK,
    CANCEL,
    CORRECTION,
    ANSWER_TO_QUESTION,
    SIDE_QUESTION,
    RESUME_TASK,
    CONTINUE_BUDGET
}

@Serializable
data class AgentTask(
    val id: String,
    val sessionId: String,
    val originalGoal: String,
    val planSteps: List<String> = emptyList(),
    val currentSubgoalIndex: Int = 0,
    val completedSteps: List<String> = emptyList(),
    val collectedFacts: List<String> = emptyList(),
    val pendingQuestion: String = "",
    val lastPackage: String = "",
    val lastStepIndex: Int = 0,
    val stepBudget: Int = DEFAULT_STEP_BUDGET,
    val status: TaskStatus = TaskStatus.ACTIVE,
    val createdAtMs: Long,
    val updatedAtMs: Long
) {
    val currentSubgoal: String
        get() = planSteps.getOrNull(currentSubgoalIndex.coerceAtLeast(0)).orEmpty()

    val remainingSteps: List<String>
        get() = if (planSteps.isEmpty()) emptyList()
        else planSteps.drop(currentSubgoalIndex.coerceIn(0, planSteps.size))

    val isResumable: Boolean
        get() = status == TaskStatus.PAUSED || status == TaskStatus.WAITING_USER || status == TaskStatus.ACTIVE

    fun withStepUpdate(
        newPlan: List<String>? = null,
        newCurrentIndex: Int? = null,
        completedStep: String? = null,
        fact: String? = null,
        pkg: String = lastPackage,
        stepIndex: Int = lastStepIndex,
        nowMs: Long = System.currentTimeMillis()
    ): AgentTask {
        val mergedPlan = if (!newPlan.isNullOrEmpty()) newPlan.map { it.trim() }.filter { it.isNotEmpty() }.take(10) else planSteps
        val updatedCompleted = if (!completedStep.isNullOrBlank()) {
            val clean = completedStep.trim().take(120)
            if (completedSteps.any { it.equals(clean, ignoreCase = true) }) completedSteps
            else (completedSteps + clean).takeLast(MAX_COMPLETED_STEPS)
        } else completedSteps
        val updatedFacts = if (!fact.isNullOrBlank()) {
            val clean = fact.trim().take(140)
            if (collectedFacts.any { it.equals(clean, ignoreCase = true) }) collectedFacts
            else (collectedFacts + clean).takeLast(MAX_COLLECTED_FACTS)
        } else collectedFacts
        val safeIdx = when {
            newCurrentIndex != null && mergedPlan.isNotEmpty() -> newCurrentIndex.coerceIn(0, mergedPlan.lastIndex)
            mergedPlan.isNotEmpty() -> currentSubgoalIndex.coerceIn(0, mergedPlan.lastIndex)
            else -> 0
        }
        return copy(
            planSteps = mergedPlan,
            currentSubgoalIndex = safeIdx,
            completedSteps = updatedCompleted,
            collectedFacts = updatedFacts,
            lastPackage = pkg.ifBlank { lastPackage },
            lastStepIndex = stepIndex,
            updatedAtMs = nowMs
        )
    }

    fun toPromptBlock(): String = buildString {
        append("TASK GOAL: ").append(originalGoal).append('\n')
        if (planSteps.isNotEmpty()) {
            append("PLAN:\n")
            planSteps.forEachIndexed { idx, step ->
                val marker = when {
                    idx < currentSubgoalIndex -> "[x]"
                    idx == currentSubgoalIndex -> "[>]"
                    else -> "[ ]"
                }
                append("  ").append(marker).append(' ').append(idx + 1).append(". ").append(step).append('\n')
            }
        }
        if (currentSubgoal.isNotBlank()) {
            append("CURRENT SUBGOAL: ").append(currentSubgoal).append('\n')
        }
        if (completedSteps.isNotEmpty()) {
            append("COMPLETED STEPS (").append(completedSteps.size).append("): ")
                .append(completedSteps.joinToString(" -> ")).append('\n')
        }
        if (collectedFacts.isNotEmpty()) {
            append("COLLECTED FACTS: ")
                .append(collectedFacts.joinToString(" | ")).append('\n')
        }
        if (pendingQuestion.isNotBlank()) {
            append("PENDING QUESTION: ").append(pendingQuestion).append('\n')
        }
        append("STEP BUDGET: ").append(lastStepIndex).append('/').append(stepBudget)
    }

    companion object {
        const val DEFAULT_STEP_BUDGET = 20
        const val BUDGET_INCREMENT = 15
        const val MAX_COMPLETED_STEPS = 25
        const val MAX_COLLECTED_FACTS = 16
    }
}
