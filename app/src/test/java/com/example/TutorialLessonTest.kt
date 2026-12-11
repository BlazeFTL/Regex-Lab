package com.example

import com.example.model.TutorialData
import org.junit.Assert.assertTrue
import org.junit.Test

class TutorialLessonTest {
  @Test
  fun everyLessonSolutionPassesItsOwnValidator() {
    TutorialData.lessons.forEach { lesson ->
      assertTrue(
        "Lesson ${lesson.id}: solution does not satisfy its validator",
        lesson.validate(lesson.solutionPattern, lesson.sampleText)
      )
    }
  }
}
