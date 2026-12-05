package com.example.ecsite.service.warehouse;

/** Test access to the warehouse shipment import's system actor, whose instance is package-private in production. */
public final class WarehouseShipmentActors {
    public static final WarehouseShipmentActor SYSTEM = WarehouseShipmentActor.INSTANCE;

    private WarehouseShipmentActors() {
    }
}
