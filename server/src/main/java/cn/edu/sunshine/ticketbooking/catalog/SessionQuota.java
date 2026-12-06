package cn.edu.sunshine.ticketbooking.catalog;

public record SessionQuota(int capacity, int reservedCount, int soldCount) {

    public SessionQuota {
        if (capacity < 0 || reservedCount < 0 || soldCount < 0
                || (long) reservedCount + soldCount > capacity) {
            throw new IllegalArgumentException("票额上限不能低于预留与已售之和，且票额各项不得为负");
        }
    }

    public int available() {
        return capacity - reservedCount - soldCount;
    }
}
