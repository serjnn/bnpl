package com.bnpl.common.constants;

public final class EventTypes {

    private EventTypes() {}

    public static final String ORDER_AUTHORIZED = "ORDER_AUTHORIZED";
    public static final String PROCESS_PAYMENT = "PROCESS_PAYMENT";
    public static final String PAYMENT_SETTLED = "PAYMENT_SETTLED";
    public static final String PAYMENT_FAILED = "PAYMENT_FAILED";
    public static final String INSTALLMENT_PAID = "INSTALLMENT_PAID";
    public static final String INSTALLMENT_OVERDUE = "INSTALLMENT_OVERDUE";
    public static final String CONTRACT_CLOSED = "CONTRACT_CLOSED";
    public static final String SEND_NOTIFICATION = "SEND_NOTIFICATION";
}
