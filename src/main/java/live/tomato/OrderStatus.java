package live.tomato;

enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    /** Which role may move an order from this status to the next one. */
    boolean allows(OrderStatus next, String role) {
        if (next == CANCELLED) {
            return switch (this) {
                case PLACED -> !role.equals("RIDER");
                case ACCEPTED -> role.equals("RESTAURANT") || role.equals("ADMIN");
                case READY -> role.equals("ADMIN");
                default -> false;
            };
        }
        return switch (this) {
            case PLACED -> next == ACCEPTED && role.equals("RESTAURANT");
            case ACCEPTED -> next == READY && role.equals("RESTAURANT");
            case READY -> next == PICKED_UP && role.equals("RIDER");
            case PICKED_UP -> next == DELIVERED && role.equals("RIDER");
            default -> false;
        };
    }
}
