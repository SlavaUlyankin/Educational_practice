package ru.mirea.vrarena;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
public final class SessionService {
    public enum TimeState { NOT_STARTED, RUNNING, ENDING_SOON, TIME_UP, COMPLETED }
    public record TimeResult(TimeState state,long remainingMin,long overtimeMin) { }
    public record FinishReport(Instant plannedEnd,Instant actualEnd,long actualMin,long overtimeMin) { }
    private final Clock clock; private final List<Booking> bookings;
    public SessionService(Clock clock,List<Booking> bookings){this.clock=Objects.requireNonNull(clock);this.bookings=Objects.requireNonNull(bookings);}
    public Instant start(Session s,Booking b){
        Objects.requireNonNull(s);Objects.requireNonNull(b);
        if(!bookings.contains(b) || !s.matches(b)) throw new IllegalArgumentException("SESSION_BOOKING_MISMATCH");
        s.verifyBookable();
        if(s.status()!=SessionStatus.PREPARED || b.status()!=BookingStatus.CONFIRMED || b.sessionId()!=null) throw new IllegalStateException("INVALID_STATE");
        if(s.playersCount!=b.players || s.durationMin!=b.durationMin) throw new IllegalArgumentException("session/booking mismatch");
        Instant now=clock.instant();b.attachSession(s.id);s.start(now);return now.plus(Duration.ofMinutes(s.durationMin));
    }
    public TimeResult timeState(Session s,int warnMin){
        return timeState(s.status(), s.startedAt(), s.durationMin, warnMin, clock.instant());
    }
    static TimeResult timeState(SessionStatus status, Instant startedAt, int durationMin, int warnMin, Instant now) {
        if(warnMin<0) throw new IllegalArgumentException("warnMin");
        if(status==SessionStatus.PREPARED) return new TimeResult(TimeState.NOT_STARTED,0,0);
        if(status==SessionStatus.COMPLETED) return new TimeResult(TimeState.COMPLETED,0,0);
        if(now.isBefore(startedAt)) throw new IllegalStateException("INVALID_TIME");
        Instant plannedEnd = startedAt.plus(Duration.ofMinutes(durationMin));
        if (now.isBefore(plannedEnd)) {
            Duration remaining = Duration.between(now, plannedEnd);
            TimeState state = remaining.compareTo(Duration.ofMinutes(warnMin)) > 0
                    ? TimeState.RUNNING : TimeState.ENDING_SOON;
            return new TimeResult(state, remaining.toMinutes(), 0);
        }
        return new TimeResult(TimeState.TIME_UP, 0, Duration.between(plannedEnd, now).toMinutes());
    }
    public FinishReport finish(Session s){
        Instant now=clock.instant();if(s.status()!=SessionStatus.IN_PROGRESS || !now.isAfter(s.startedAt())) throw new IllegalStateException("INVALID_STATE_OR_TIME");
        FinishReport report = finishReport(s.startedAt(), now, s.durationMin);
        s.finish(now);bookings.stream().filter(b->b.id==s.bookingId && Objects.equals(b.sessionId(),s.id) && b.status()==BookingStatus.CONFIRMED).forEach(b->b.setStatus(BookingStatus.COMPLETED));return report;
    }
    static FinishReport finishReport(Instant startedAt, Instant endedAt, int durationMin) {
        Instant planned = startedAt.plus(Duration.ofMinutes(durationMin));
        return new FinishReport(planned, endedAt, Duration.between(startedAt, endedAt).toMinutes(),
                Math.max(0, Duration.between(planned, endedAt).toMinutes()));
    }
}
