package ai.koudai.chat;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/** 每隔一段时间醒来一次，交给 Proactive 判断要不要主动说话 */
public class ProactiveWorker extends Worker {

    public ProactiveWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        try {
            Proactive.run(getApplicationContext());
        } catch (Throwable ignored) { }
        return Result.success();   // 失败也不重试，等下一个周期
    }
}
