//! One shared, paced read of something expensive: Rocky's status.
//!
//! On a replica with a long history one status read keeps Rocky's only
//! thread busy for tens of seconds, and everything else queues behind it.
//! Several loops ask for the status on their own timers (the status log,
//! the host's replica check, the leader's view of a host that is down), so
//! together they kept a core busy all day. They share one read here: a
//! quick read is never kept, and after a slow one everybody gets its result
//! until [`PAUSE_FACTOR`] times its duration has passed.

use std::future::Future;
use std::sync::PoisonError;
use std::time::{Duration, Instant};

/// A read faster than this costs too little to be worth an older answer.
const SLOW: Duration = Duration::from_secs(1);
/// How long a slow read's result stays in use, as a multiple of the time it
/// took: the reads then take at most about a twentieth of Rocky's thread.
const PAUSE_FACTOR: u32 = 20;
/// The longest a result stays in use.
const MAX_PAUSE: Duration = Duration::from_secs(15 * 60);

/// How long the result of a read that `took` this long stays in use.
fn pause_after(took: Duration) -> Duration {
    if took < SLOW {
        Duration::ZERO
    } else {
        took.saturating_mul(PAUSE_FACTOR).min(MAX_PAUSE)
    }
}

struct Kept<T> {
    value: T,
    /// When the read began: the value says nothing about later.
    began: Instant,
    until: Instant,
}

/// The last slow read's result, and the one read running now.
pub(crate) struct Paced<T> {
    kept: std::sync::Mutex<Option<Kept<T>>>,
    /// Held during a read, so that others wait for its result instead of
    /// queueing a second read behind it.
    reading: tokio::sync::Mutex<()>,
}

impl<T> Default for Paced<T> {
    fn default() -> Self {
        Self {
            kept: std::sync::Mutex::new(None),
            reading: tokio::sync::Mutex::new(()),
        }
    }
}

impl<T: Clone> Paced<T> {
    /// The result still in use, or that of `read`, and its age.
    pub(crate) async fn get<E>(
        &self,
        read: impl Future<Output = Result<T, E>>,
    ) -> Result<(T, Duration), E> {
        let _reading = self.reading.lock().await;
        if let Some(kept) = self.kept(Instant::now()) {
            return Ok(kept);
        }
        let began = Instant::now();
        let value = read.await?;
        self.keep(value.clone(), began, Instant::now());
        Ok((value, began.elapsed()))
    }

    /// Drops the result in use: what it says was just changed.
    pub(crate) fn forget(&self) {
        *self.kept.lock().unwrap_or_else(PoisonError::into_inner) = None;
    }

    fn keep(&self, value: T, began: Instant, ended: Instant) {
        let pause = pause_after(ended.saturating_duration_since(began));
        *self.kept.lock().unwrap_or_else(PoisonError::into_inner) =
            (!pause.is_zero()).then(|| Kept {
                value,
                began,
                until: ended + pause,
            });
    }

    fn kept(&self, now: Instant) -> Option<(T, Duration)> {
        self.kept
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .as_ref()
            .filter(|kept| now < kept.until)
            .map(|kept| {
                (
                    kept.value.clone(),
                    now.saturating_duration_since(kept.began),
                )
            })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::convert::Infallible;
    use std::sync::atomic::{AtomicU32, Ordering};

    #[test]
    fn a_slow_result_stays_in_use_in_proportion_to_its_cost() {
        assert_eq!(pause_after(Duration::from_millis(999)), Duration::ZERO);
        assert_eq!(
            pause_after(Duration::from_secs(6)),
            Duration::from_secs(120)
        );
        assert_eq!(pause_after(Duration::from_secs(600)), MAX_PAUSE);

        let paced = Paced::default();
        let began = Instant::now();
        let ended = began + Duration::from_secs(6);
        paced.keep(1, began, ended);
        let last = ended + Duration::from_secs(119);
        assert_eq!(paced.kept(last), Some((1, Duration::from_secs(125))));
        assert_eq!(paced.kept(ended + Duration::from_secs(120)), None);
    }

    #[tokio::test]
    async fn only_a_slow_result_is_shared_and_until_it_is_forgotten() {
        let paced = Paced::default();
        let reads = AtomicU32::new(0);
        let read = || async { Ok::<_, Infallible>(reads.fetch_add(1, Ordering::SeqCst)) };
        assert_eq!(paced.get(read()).await.unwrap().0, 0);
        assert_eq!(paced.get(read()).await.unwrap().0, 1, "a quick read again");
        let ended = Instant::now();
        paced.keep(7, ended - Duration::from_secs(5), ended);
        let (value, age) = paced.get(read()).await.unwrap();
        assert_eq!(value, 7);
        assert!(age >= Duration::from_secs(5));
        paced.forget();
        assert_eq!(paced.get(read()).await.unwrap().0, 2);
    }

    #[tokio::test]
    async fn callers_wait_for_the_slow_read_that_runs() {
        let paced = Paced::default();
        let reads = AtomicU32::new(0);
        let read = || async {
            tokio::time::sleep(SLOW + Duration::from_millis(50)).await;
            Ok::<_, Infallible>(reads.fetch_add(1, Ordering::SeqCst))
        };
        let (a, b) = tokio::join!(paced.get(read()), paced.get(read()));
        assert_eq!((a.unwrap().0, b.unwrap().0), (0, 0));
        assert_eq!(reads.load(Ordering::SeqCst), 1);
    }
}
