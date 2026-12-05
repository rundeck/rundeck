package rundeck.services

import grails.gorm.transactions.Transactional
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.annotation.Propagation
import spock.lang.Specification

/**
 * Pins the transaction propagation of ScheduledExecutionService methods that wait.
 */
class ScheduledExecutionServiceTransactionSpec extends Specification {

    def "reclaimAndScheduleJobByJob suspends any caller transaction while it waits"() {
        when:
        def method = ScheduledExecutionService.getMethod('reclaimAndScheduleJobByJob')
        def annotation = method.getAnnotation(Transactional)

        then:
        annotation != null
        annotation.propagation() == Propagation.NOT_SUPPORTED

        and: 'the transform generated the wrapper, so the propagation is applied at runtime'
        ScheduledExecutionService.declaredMethods.any {
            it.name.startsWith('$tt__') && it.name.endsWith('reclaimAndScheduleJobByJob') &&
                    it.parameterTypes.toList() == [TransactionStatus]
        }
    }
}
