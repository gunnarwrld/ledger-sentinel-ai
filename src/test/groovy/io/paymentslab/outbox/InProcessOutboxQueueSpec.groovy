package io.paymentslab.outbox

import spock.lang.Specification

class InProcessOutboxQueueSpec extends Specification {

    def "publish refuses a message once the queue holds its capacity, and adds nothing"() {
        given:
        def queue = new InProcessOutboxQueue(2)
        2.times { queue.publish(message()) }

        when:
        queue.publish(message())

        then:
        thrown(InProcessOutboxQueue.QueueFullException)
        queue.queued() == 2
    }

    def "release drops a lease without putting the message back"() {
        given:
        def queue = new InProcessOutboxQueue(4)
        queue.publish(message())
        def delivery = queue.poll(100)

        when:
        queue.release(delivery)

        then:
        queue.inFlight() == 0
        queue.queued() == 0
        queue.requeueInFlight() == 0
    }

    private static OutboxMessage message() {
        new OutboxMessage(1L, UUID.randomUUID(), "transfer", UUID.randomUUID(), "transfer.posted", "{}")
    }
}
