package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.RewardDelivery;

/**
 * Structured outcome for persisting a queued reward or tracked delivery.
 */
public record QueueResult(
        Status status,
        String deliveryId,
        RewardDelivery existingDelivery,
        String errorMessage
) {

    public enum Status {
        SUCCESS,
        ALREADY_EXISTS,
        STORAGE_ERROR
    }

    public QueueResult {
        status = status == null ? Status.STORAGE_ERROR : status;
        deliveryId = deliveryId == null ? "" : deliveryId;
        errorMessage = errorMessage == null ? "" : errorMessage;
    }

    public boolean isSuccess() {
        return status == Status.SUCCESS;
    }

    public boolean isAlreadyExists() {
        return status == Status.ALREADY_EXISTS;
    }

    public boolean isError() {
        return status == Status.STORAGE_ERROR;
    }

    public static QueueResult success(String deliveryId) {
        return new QueueResult(Status.SUCCESS, deliveryId, null, "");
    }

    public static QueueResult alreadyExists(String deliveryId, RewardDelivery existingDelivery) {
        return new QueueResult(Status.ALREADY_EXISTS, deliveryId, existingDelivery, "");
    }

    public static QueueResult storageError(String deliveryId, String errorMessage) {
        return new QueueResult(Status.STORAGE_ERROR, deliveryId, null, errorMessage);
    }
}
