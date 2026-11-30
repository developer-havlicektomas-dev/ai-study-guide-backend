package dev.havlicek.studyguide

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication

@SpringBootApplication
@ConfigurationPropertiesScan
class StudyGuideApplication

fun main(args: Array<String>) {
    runApplication<StudyGuideApplication>(*args)
}
