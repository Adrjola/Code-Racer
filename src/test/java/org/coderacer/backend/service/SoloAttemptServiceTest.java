package org.coderacer.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.coderacer.backend.enums.Category;
import org.coderacer.backend.enums.Difficulty;
import org.coderacer.backend.enums.SnippetLifecycle;
import org.coderacer.backend.enums.SoloAttemptState;
import org.coderacer.backend.enums.UserRole;
import org.coderacer.backend.exception.OneActiveAttemptConflictException;
import org.coderacer.backend.exception.ProgressSequenceException;
import org.coderacer.backend.exception.SoloAttemptNotActiveException;
import org.coderacer.backend.exception.SoloAttemptNotFoundException;
import org.coderacer.backend.exception.SoloAttemptOwnershipException;
import org.coderacer.backend.exception.SoloAttemptSnippetUnavailableException;
import org.coderacer.backend.model.CodeSnippet;
import org.coderacer.backend.model.SoloAttempt;
import org.coderacer.backend.model.User;
import org.coderacer.backend.repository.CodeSnippetRepository;
import org.coderacer.backend.repository.SoloAttemptRepository;
import org.coderacer.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class SoloAttemptServiceTest {

  @Mock private SoloAttemptRepository soloAttemptRepository;
  @Mock private UserRepository userRepository;
  @Mock private CodeSnippetRepository codeSnippetRepository;

  private ActiveAttemptStateStore activeAttemptStateStore;
  private SoloAttemptResultCalculator resultCalculator;
  private SoloAttemptLifecycleService lifecycleService;
  private Clock clock;
  private SoloAttemptService service;

  private final Instant now = Instant.parse("2026-01-01T00:00:00Z");
  private final UUID userId = UUID.randomUUID();
  private final UUID snippetId = UUID.randomUUID();
  private final UUID attemptId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    lenient()
        .when(soloAttemptRepository.findWithLockById(any()))
        .thenAnswer(invocation -> soloAttemptRepository.findById(invocation.getArgument(0)));
    activeAttemptStateStore = new ActiveAttemptStateStore(soloAttemptRepository);
    resultCalculator = new SoloAttemptResultCalculator();
    lifecycleService = new SoloAttemptLifecycleService(soloAttemptRepository);
    clock = Clock.fixed(now, ZoneOffset.UTC);
    service =
        new SoloAttemptService(
            soloAttemptRepository,
            userRepository,
            codeSnippetRepository,
            activeAttemptStateStore,
            resultCalculator,
            lifecycleService,
            new SoloAttemptStaleness(),
            clock);
  }

  private User user() {
    User user = new User();
    user.setEmail("alice@example.com");
    user.setUsername("alice");
    user.setPasswordHash("hashed-password");
    user.setRole(UserRole.USER);
    user.setEmailVerified(true);
    user.setDeleted(false);
    ReflectionTestUtils.setField(user, "id", userId);
    return user;
  }

  private Category category() {
    return Category.JAVA;
  }

  private CodeSnippet snippet() {
    CodeSnippet snippet = new CodeSnippet("hello", "hello", "hash", Difficulty.EASY, category());
    ReflectionTestUtils.setField(snippet, "id", snippetId);
    return snippet;
  }

  private CodeSnippet snippet(SnippetLifecycle lifecycle) {
    CodeSnippet snippet = snippet();
    ReflectionTestUtils.setField(snippet, "lifecycle", lifecycle);
    return snippet;
  }

  private SoloAttempt newAttempt(Instant startedAt) {
    SoloAttempt attempt = new SoloAttempt(user(), snippet(), Difficulty.EASY, startedAt);
    ReflectionTestUtils.setField(attempt, "id", attemptId);
    return attempt;
  }

  @Test
  void startSavesNewAttemptInCountdownState() {
    when(userRepository.findById(userId)).thenReturn(Optional.of(user()));
    when(codeSnippetRepository.findById(snippetId)).thenReturn(Optional.of(snippet()));
    when(soloAttemptRepository.saveAndFlush(any(SoloAttempt.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    SoloAttempt result = service.start(userId, snippetId);

    assertThat(result.getState()).isEqualTo(SoloAttemptState.COUNTDOWN);
    assertThat(result.getDifficulty()).isEqualTo(Difficulty.EASY);
    assertThat(result.getStartedAt()).isEqualTo(now.plusSeconds(3));
  }

  @Test
  void startTranslatesConstraintViolationToConflict() {
    when(userRepository.findById(userId)).thenReturn(Optional.of(user()));
    when(codeSnippetRepository.findById(snippetId)).thenReturn(Optional.of(snippet()));
    when(soloAttemptRepository.saveAndFlush(any(SoloAttempt.class)))
        .thenThrow(new DataIntegrityViolationException("duplicate active attempt"));

    assertThrows(OneActiveAttemptConflictException.class, () -> service.start(userId, snippetId));
  }

  @Test
  void startRetiresAnAbandonedCountdownThatNeverBegan() {
    when(userRepository.findById(userId)).thenReturn(Optional.of(user()));
    when(codeSnippetRepository.findById(snippetId)).thenReturn(Optional.of(snippet()));
    SoloAttempt stranded = liveAttempt(now.minusSeconds(120), SoloAttemptState.COUNTDOWN);
    when(soloAttemptRepository.findFirstWithLockByUserIdAndStateIn(eq(userId), any()))
        .thenReturn(Optional.of(stranded));
    when(soloAttemptRepository.saveAndFlush(any(SoloAttempt.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    SoloAttempt result = service.start(userId, snippetId);

    assertThat(stranded.getState()).isEqualTo(SoloAttemptState.EXPIRED);
    assertThat(result.getState()).isEqualTo(SoloAttemptState.COUNTDOWN);
  }

  @Test
  void startRetiresAnActiveRaceNobodyIsTypingIn() {
    when(userRepository.findById(userId)).thenReturn(Optional.of(user()));
    when(codeSnippetRepository.findById(snippetId)).thenReturn(Optional.of(snippet()));
    SoloAttempt stranded = liveAttempt(now.minusSeconds(300), SoloAttemptState.ACTIVE);
    stranded.recordProgress(5, 1, now.minusSeconds(120));
    when(soloAttemptRepository.findFirstWithLockByUserIdAndStateIn(eq(userId), any()))
        .thenReturn(Optional.of(stranded));
    when(soloAttemptRepository.saveAndFlush(any(SoloAttempt.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    service.start(userId, snippetId);

    assertThat(stranded.getState()).isEqualTo(SoloAttemptState.EXPIRED);
  }

  @Test
  void startStillConflictsWithARaceThatIsBeingTyped() {
    when(userRepository.findById(userId)).thenReturn(Optional.of(user()));
    when(codeSnippetRepository.findById(snippetId)).thenReturn(Optional.of(snippet()));
    SoloAttempt busy = liveAttempt(now.minusSeconds(30), SoloAttemptState.ACTIVE);
    busy.recordProgress(12, 3, now.minusSeconds(2));
    when(soloAttemptRepository.findFirstWithLockByUserIdAndStateIn(eq(userId), any()))
        .thenReturn(Optional.of(busy));
    when(soloAttemptRepository.saveAndFlush(any(SoloAttempt.class)))
        .thenThrow(new DataIntegrityViolationException("duplicate active attempt"));

    assertThrows(OneActiveAttemptConflictException.class, () -> service.start(userId, snippetId));
    assertThat(busy.getState()).isEqualTo(SoloAttemptState.ACTIVE);
  }

  private SoloAttempt liveAttempt(Instant startedAt, SoloAttemptState state) {
    SoloAttempt attempt = new SoloAttempt(user(), snippet(), Difficulty.EASY, startedAt);
    ReflectionTestUtils.setField(attempt, "id", UUID.randomUUID());
    if (state == SoloAttemptState.ACTIVE) {
      attempt.activate();
    }
    return attempt;
  }

  @Test
  void startThrowsNotFoundWhenUserMissing() {
    when(userRepository.findById(userId)).thenReturn(Optional.empty());

    assertThrows(SoloAttemptNotFoundException.class, () -> service.start(userId, snippetId));
  }

  @Test
  void startRejectsDeletedSnippet() {
    when(userRepository.findById(userId)).thenReturn(Optional.of(user()));
    when(codeSnippetRepository.findById(snippetId))
        .thenReturn(Optional.of(snippet(SnippetLifecycle.DELETED)));

    assertThrows(
        SoloAttemptSnippetUnavailableException.class, () -> service.start(userId, snippetId));
  }

  @Test
  void submitProgressThrowsOwnershipExceptionForWrongUser() {
    SoloAttempt attempt = newAttempt(now.plusSeconds(3));
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));

    UUID otherUserId = UUID.randomUUID();
    assertThrows(
        SoloAttemptOwnershipException.class,
        () -> service.submitProgress(attemptId, otherUserId, 1, "h"));
  }

  @Test
  void submitProgressThrowsNotFoundForMissingAttempt() {
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.empty());

    assertThrows(
        SoloAttemptNotFoundException.class,
        () -> service.submitProgress(attemptId, userId, 1, "h"));
  }

  @Test
  void submitProgressRejectsProgressBeforeStartedAt() {
    SoloAttempt attempt = newAttempt(now.plusSeconds(3));
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));

    assertThrows(
        SoloAttemptNotActiveException.class,
        () -> service.submitProgress(attemptId, userId, 1, "h"));
  }

  @Test
  void submitProgressActivatesAndAdvancesOffsetOnceStarted() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(1));
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));
    when(soloAttemptRepository.saveAndFlush(any(SoloAttempt.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    ProgressResult result = service.submitProgress(attemptId, userId, 1, "he");

    assertThat(result.attempt().getState()).isEqualTo(SoloAttemptState.ACTIVE);
    assertThat(result.acceptedOffset()).isEqualTo(2);
  }

  @Test
  void submitProgressCompletesWhenOffsetReachesCanonicalLength() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(1));
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));
    when(soloAttemptRepository.saveAndFlush(any(SoloAttempt.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    ProgressResult result = service.submitProgress(attemptId, userId, 1, "hello");

    assertThat(result.attempt().getState()).isEqualTo(SoloAttemptState.COMPLETED);
    assertThat(result.attempt().getCpm()).isNotNull();
    assertThat(result.attempt().getDurationMs()).isNotNull();
    assertThat(activeAttemptStateStore.get(attemptId)).isEmpty();
  }

  @Test
  void submitProgressReturnsExistingResultWhenAlreadyCompleted() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(10));
    attempt.activate();
    attempt.complete(now.minusSeconds(1), 5000, 60);
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));

    ProgressResult result = service.submitProgress(attemptId, userId, 1, "hello");

    assertThat(result.attempt().getState()).isEqualTo(SoloAttemptState.COMPLETED);
    assertThat(result.attempt().getCpm()).isEqualTo(60);
    verify(soloAttemptRepository, never()).saveAndFlush(any());
  }

  @Test
  void submitProgressReturnsTheFinishedResultWhenADuplicateBatchLosesTheRace() {
    // The loser of a duplicate finishing batch must still report the finished race.
    SoloAttempt live = newAttempt(now.minusSeconds(5));
    live.activate();
    live.recordProgress(2, 1, now.minusSeconds(1));

    SoloAttempt finished = newAttempt(now.minusSeconds(5));
    finished.activate();
    finished.complete(now, 5_000, 60);
    finished.recordProgress(5, 0, null);

    AtomicInteger reads = new AtomicInteger();
    when(soloAttemptRepository.findById(attemptId))
        .thenAnswer(invocation -> Optional.of(reads.getAndIncrement() < 2 ? live : finished));

    ProgressResult result = service.submitProgress(attemptId, userId, 2, "llo");

    assertThat(result.attempt().getState()).isEqualTo(SoloAttemptState.COMPLETED);
    assertThat(result.attempt().getCpm()).isEqualTo(60);
  }

  @Test
  void submitProgressReturnsRefreshedCompletedAttemptWhenLiveStateIsMissing() {
    SoloAttempt active = newAttempt(now.minusSeconds(5));
    active.activate();
    SoloAttempt completed = newAttempt(now.minusSeconds(5));
    completed.activate();
    completed.complete(now, 5_000, 60);
    when(soloAttemptRepository.findById(attemptId))
        .thenReturn(Optional.of(active))
        .thenReturn(Optional.of(active))
        .thenReturn(Optional.of(completed));

    ProgressResult result = service.submitProgress(attemptId, userId, 1, "h");

    assertThat(result.attempt()).isSameAs(completed);
    assertThat(result.acceptedOffset()).isEqualTo(5);
    verify(soloAttemptRepository, never()).saveAndFlush(any());
  }

  @Test
  void submitProgressInvalidatesActiveAttemptWhenLiveStateIsMissing() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(5));
    attempt.activate();
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));

    SoloAttemptNotActiveException error =
        assertThrows(
            SoloAttemptNotActiveException.class,
            () -> service.submitProgress(attemptId, userId, 1, "h"));

    assertThat(error).hasMessage("Live progress state unavailable; attempt invalidated");
    assertThat(attempt.getState()).isEqualTo(SoloAttemptState.INVALIDATED);
    verify(soloAttemptRepository).saveAndFlush(attempt);
  }

  @Test
  void submitProgressPropagatesSequenceErrorWhenAttemptIsStillActive() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(5));
    attempt.activate();
    attempt.recordProgress(2, 1, now.minusSeconds(1));
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));

    ProgressSequenceException error =
        assertThrows(
            ProgressSequenceException.class,
            () -> service.submitProgress(attemptId, userId, 3, "l"));

    assertThat(error).hasMessage("Expected sequence 2 but received 3");
    assertThat(attempt.getState()).isEqualTo(SoloAttemptState.ACTIVE);
    assertThat(attempt.getAcceptedOffset()).isEqualTo(2);
    verify(soloAttemptRepository, never()).saveAndFlush(any());
  }

  @Test
  void submitProgressClearsLiveStateAndReloadsAfterOptimisticLockConflict() {
    SoloAttempt active = newAttempt(now.minusSeconds(5));
    active.activate();
    active.recordProgress(0, 0, now.minusSeconds(5));
    SoloAttempt completed = newAttempt(now.minusSeconds(5));
    completed.activate();
    completed.complete(now, 4_000, 75);
    completed.recordProgress(5, 1, now);

    AtomicReference<SoloAttempt> storedAttempt = new AtomicReference<>(active);
    when(soloAttemptRepository.findById(attemptId))
        .thenAnswer(invocation -> Optional.of(storedAttempt.get()));
    when(soloAttemptRepository.saveAndFlush(active))
        .thenAnswer(
            invocation -> {
              storedAttempt.set(completed);
              throw new OptimisticLockingFailureException("Another request completed the attempt");
            });

    ProgressResult result = service.submitProgress(attemptId, userId, 1, "hello");

    assertThat(result.attempt()).isSameAs(completed);
    assertThat(result.acceptedOffset()).isEqualTo(5);
    assertThat(activeAttemptStateStore.get(attemptId)).isEmpty();
  }

  @Test
  void submitProgressRejectsProgressOnAbandonedAttempt() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(10));
    attempt.abandon();
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));

    assertThrows(
        SoloAttemptNotActiveException.class,
        () -> service.submitProgress(attemptId, userId, 1, "hello"));
  }

  @Test
  void abandonTranslatesIllegalTransitionToConflict() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(10));
    attempt.activate();
    attempt.complete(now.minusSeconds(1), 5000, 60);
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));

    assertThrows(SoloAttemptNotActiveException.class, () -> service.abandon(attemptId, userId));
  }

  @Test
  void abandonSucceedsForActiveAttempt() {
    SoloAttempt attempt = newAttempt(now.minusSeconds(10));
    attempt.activate();
    when(soloAttemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));
    when(soloAttemptRepository.save(any(SoloAttempt.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    SoloAttempt result = service.abandon(attemptId, userId);

    assertThat(result.getState()).isEqualTo(SoloAttemptState.ABANDONED);
  }
}
