// A T3 question full screen (QuestionScreen), as its sticky notification
// opens it: one with a single choice, and two on one screen, the second with
// several choices.

package at.quickme.prism.previews

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import at.quickme.prism.QuestionScreen

/** The sample question at [index]. */
@Composable
private fun SampleQuestion(index: Int) {
    val state = remember { sampleQuestions() }
    QuestionScreen(state.questions[index], state, onAnswered = {})
}

/** A question with one choice. */
@ScreenPreviews
@Composable
private fun QuestionPreview() = Themed { SampleQuestion(0) }

/** Two questions on one screen, the second with several choices. */
@ScreenPreviews
@Composable
private fun QuestionsPreview() = Themed { SampleQuestion(1) }
