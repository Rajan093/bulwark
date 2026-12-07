# Orders and shipping

## What the order statuses mean
- CONFIRMED: payment succeeded and stock is reserved. The order has not shipped yet and can still be cancelled.
- SHIPPED: the order is on its way. It can no longer be cancelled.
- DELIVERED: the order arrived. The return window of {{refund.window_days}} days starts on the delivery date.
- CANCELLED: the order was cancelled and the money returned.
- REFUNDED: the whole order amount was refunded after delivery.
- FAILED: the order could not be completed. Nothing was charged, or the charge was reversed.
- PENDING: the order is still being processed. This normally takes a few seconds.
- COMPENSATION_PENDING: something went wrong while processing and the system is still reversing it. The customer is not charged for a failed order. The status resolves by itself, and the customer should check again later.

## What the assistant cannot do: change my delivery address, replacements, coupons
The assistant cannot change a delivery address, change the contents of an order, speed up delivery or track a parcel with the carrier. It also cannot offer replacements or coupons.
