package ai.koudai.chat;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** 系统定时任务：醒来一次，交给 Proactive 判断要不要主动说话 */
public class ProactiveJobService extends JobService {

    private volatile boolean running = false;

    @Override
    public boolean onStartJob(final JobParameters params) {
        running = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Proactive.run(getApplicationContext());
                } catch (Throwable ignored) {
                    // 失败就等下一个周期
                }
                running = false;
                jobFinished(params, false);
            }
        }).start();
        return true;   // 告诉系统"还没干完"
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return running;   // 被系统打断时，如果还没跑完就请求重试
    }
}
