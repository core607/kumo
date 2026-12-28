-- Check waiting work for one system before releasing its allocation.
CREATE INDEX kq_task_status_env_app ON kq_task (status, env, app);
