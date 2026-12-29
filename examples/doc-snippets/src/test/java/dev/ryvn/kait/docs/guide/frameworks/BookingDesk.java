package dev.ryvn.kait.docs.guide.frameworks;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

// region desk
class BookingDesk {
    private final JdbcTemplate database;

    BookingDesk(JdbcTemplate database) {
        this.database = database;
    }

    @Transactional
    public String cancel(String id) {
        int cancelled = database.update("DELETE FROM bookings WHERE id = ?", id);
        return cancelled == 1 ? "Booking " + id + " is cancelled." : "There is no booking " + id + ".";
    }
}
// endregion

class RepairedDesk extends BookingDesk {
    private final JdbcTemplate database;

    RepairedDesk(JdbcTemplate database) {
        super(database);
        this.database = database;
    }

    @Override
    // region repair
    @Transactional
    public String cancel(String id) {
        int cancelled = database.update("UPDATE bookings SET status = 'cancelled' WHERE id = ?", id);
        return cancelled == 1 ? "Booking " + id + " is cancelled." : "There is no booking " + id + ".";
    }
    // endregion
}
