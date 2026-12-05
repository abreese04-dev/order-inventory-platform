package dev.orderplatform.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class RequestHasherTest {

    @Test
    void sameItemsInDifferentOrderHashTheSame() {
        String a = RequestHasher.hash(new PlaceOrderRequest(List.of(new OrderLine(1L, 2), new OrderLine(3L, 4))));
        String b = RequestHasher.hash(new PlaceOrderRequest(List.of(new OrderLine(3L, 4), new OrderLine(1L, 2))));

        assertThat(a).isEqualTo(b).hasSize(64);
    }

    @Test
    void differentQuantitiesOrProductsHashDifferently() {
        String base = RequestHasher.hash(new PlaceOrderRequest(List.of(new OrderLine(1L, 2))));

        assertThat(RequestHasher.hash(new PlaceOrderRequest(List.of(new OrderLine(1L, 3))))).isNotEqualTo(base);
        assertThat(RequestHasher.hash(new PlaceOrderRequest(List.of(new OrderLine(2L, 2))))).isNotEqualTo(base);
        // "1x2,3x4" vs "1x23,..." style ambiguities are prevented by the separators.
        assertThat(RequestHasher.hash(new PlaceOrderRequest(List.of(new OrderLine(12L, 2)))))
                .isNotEqualTo(RequestHasher.hash(new PlaceOrderRequest(List.of(new OrderLine(1L, 22)))));
    }
}
