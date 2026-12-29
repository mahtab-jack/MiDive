package com.midive.agent.agent

import com.midive.agent.data.AgentTask

/**
 * Guards against small models declaring `done` with future-tense promises
 * ("Once it loads, I'll click your profile picture") while a loading screen
 * or unfinished subgoal still remains.
 */
object PrematureDoneDetector {

    private val FUTURE_PROMISE_PATTERNS = listOf(
        Regex("\\bonce\\s+(?:it|the\\s+app|this|discord|youtube|the\\s+page|it's|everything)\\s+(?:is\\s+)?(?:fully\\s+)?load", RegexOption.IGNORE_CASE),
        Regex("\\bafter\\s+(?:it|the\\s+app|this)\\s+loads", RegexOption.IGNORE_CASE),
        Regex("\\bi(?:'ll|\\s+will)\\s+(?:be\\s+able\\s+to\\s+)?(?:click|tap|press|search|type|scroll|open|find|play|select|send|go)", RegexOption.IGNORE_CASE),
        Regex("\\bcurrently\\s+(?:showing|on)\\s+(?:the\\s+)?loading\\s+screen", RegexOption.IGNORE_CASE),
        Regex("\\bstill\\s+loading\\b", RegexOption.IGNORE_CASE),
        Regex("\\bwaiting\\s+for\\s+(?:it|the\\s+app|the\\s+screen|the\\s+page)\\s+to\\s+load", RegexOption.IGNORE_CASE),
        Regex("\\bload\\s+होने\\s+के\\s+बाद\\s+(?:मैं|क्लिक|टैप)"),
        Regex("\\bअभी\\s+लोड\\s+हो\\s+रहा\\s+है\\b")
    )

    fun isPremature(summary: String, task: AgentTask?, nodeCount: Int): Boolean {
        val text = summary.trim()
        if (text.isEmpty()) return false
        if (FUTURE_PROMISE_PATTERNS.any { it.containsMatchIn(text) }) return true

        // If the screen is completely empty (splash screen) and the task still has pending subgoals, don't quit.
        if (nodeCount == 0 && task != null && task.planSteps.size > 1 && task.currentSubgoalIndex < task.planSteps.lastIndex) {
            return true
        }
        return false
    }
}
