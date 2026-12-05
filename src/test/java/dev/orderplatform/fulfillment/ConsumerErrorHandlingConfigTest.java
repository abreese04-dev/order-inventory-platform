package dev.orderplatform.fulfillment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.transaction.CannotCreateTransactionException;

class ConsumerErrorHandlingConfigTest {

    @Test
    void databaseOutagesAreRecognisedEvenWhenWrappedByTheListenerContainer() {
        assertThat(ConsumerErrorHandlingConfig.isDatabaseUnavailable(
                new ListenerExecutionFailedException("listener failed",
                        new CannotCreateTransactionException("no connection")))).isTrue();
        assertThat(ConsumerErrorHandlingConfig.isDatabaseUnavailable(
                new DataAccessResourceFailureException("connection refused"))).isTrue();
        assertThat(ConsumerErrorHandlingConfig.isDatabaseUnavailable(new QueryTimeoutException("slow"))).isTrue();
    }

    @Test
    void businessFailuresAreNotTreatedAsOutages() {
        assertThat(ConsumerErrorHandlingConfig.isDatabaseUnavailable(new IllegalStateException("unknown order")))
                .isFalse();
        assertThat(ConsumerErrorHandlingConfig.isDatabaseUnavailable(
                new ListenerExecutionFailedException("listener failed", new IllegalArgumentException("bad"))))
                .isFalse();
    }
}
