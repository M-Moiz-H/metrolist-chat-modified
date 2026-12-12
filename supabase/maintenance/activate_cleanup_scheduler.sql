begin;

select cron.schedule(
    'lt-independent-storage-cleanup',
    '*/5 * * * *',
    'select private.lt_dispatch_cleanup();'
);

select cron.schedule(
    'lt-guarded-room-expiration',
    '2-59/5 * * * *',
    'select private.lt_expire_abandoned_rooms();'
);

select cron.schedule(
    'lt-maintenance-log-retention',
    '17 3 * * *',
    $job$
    delete from cron.job_run_details
    where end_time < now() - interval '7 days'
      and jobid in (
          select jobid
          from cron.job
          where jobname in (
              'lt-cleanup-monitor',
              'lt-independent-storage-cleanup',
              'lt-guarded-room-expiration',
              'lt-maintenance-log-retention'
          )
      );
    $job$
);

commit;
