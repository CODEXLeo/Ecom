package com.microservice.orders.order.service;

import java.util.UUID;

/** A stock reservation made for one order line. */
record ReservationHandle(UUID reservationId, ResolvedItem item) {
}
