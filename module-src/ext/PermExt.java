package ext;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;

/**
 * 两个权限的运行时引导（都不需要 root）。
 *
 * ① Android 13+ 通知权限（POST_NOTIFICATIONS）
 *    nPlayer 1.8.0.7 的条件编译只做到 API 31，清单里没有该权限、代码也从不请求，
 *    Android 13+ 上普通通知（下载完成/错误/投屏状态）会静默丢弃。
 *    （前台服务通知系统豁免，后台播放通知仍在。）
 *
 * ② Android 11+ 全文件访问（MANAGE_EXTERNAL_STORAGE）
 *    nPlayer 的本地浏览走 File.listFiles() 直接路径，而 Android 11+ 的分区存储
 *    只放行媒体集合；本包 targetSdk 33 又没有 READ_MEDIA_*，不开启就是"什么都看不到"
 *    （连视频也看不到，不是只能看视频）。
 *    这是特殊权限，只能引导用户去系统设置里打开，无法用 requestPermissions 弹窗。
 *
 * 清单里的 <uses-permission> 由 LSPatch `--add-permission` 注入。
 */
public final class PermExt {

    private static final String POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";
    private static final int REQ_CODE = 0x4e50;   // "NP"

    private static boolean sNotifRequested;
    private static boolean sAllFilesPrompted;

    private PermExt() {
    }

    public static void onAppCreate(Context ctx) {
        // 全文件访问从 API 30 起才存在，通知从 33 起才需要；取低的那条做注册门槛
        if (Build.VERSION.SDK_INT < 30 || !(ctx instanceof Application)) {
            return;
        }
        try {
            ((Application) ctx).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                }

                @Override
                public void onActivityStarted(Activity activity) {
                }

                @Override
                public void onActivityResumed(Activity activity) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        requestNotificationOnce(activity);
                    }
                    ensureAllFilesAccess(activity);
                }

                @Override
                public void onActivityPaused(Activity activity) {
                }

                @Override
                public void onActivityStopped(Activity activity) {
                }

                @Override
                public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(Activity activity) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 通知

    private static void requestNotificationOnce(Activity activity) {
        if (sNotifRequested || activity == null) {
            return;
        }
        sNotifRequested = true;
        try {
            if (activity.checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(new String[]{POST_NOTIFICATIONS}, REQ_CODE);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 全文件访问

    private static void ensureAllFilesAccess(Activity activity) {
        if (sAllFilesPrompted || activity == null) {
            return;
        }
        // 启动页一闪而过，弹在那里用户看不到
        String cls = activity.getClass().getName();
        if (cls.endsWith("SplashActivity") || cls.endsWith("PermissionActivity")) {
            return;
        }
        try {
            if (Environment.isExternalStorageManager()) {
                sAllFilesPrompted = true;   // 已授权，本次进程不用再查
                return;
            }
        } catch (Throwable ignored) {
            return;                          // 拿不到状态就别乱弹
        }
        sAllFilesPrompted = true;
        showAllFilesDialog(activity);
    }

    private static void showAllFilesDialog(final Activity activity) {
        try {
            new AlertDialog.Builder(activity)
                    .setTitle("需要「所有文件访问」")
                    .setMessage("nPlayer 用直接路径浏览文件。Android 11 起，不开这个权限就看不到手机存储里的视频、字幕和压缩包。\n\n"
                            + "点「去开启」→ 找到 nPlayer → 打开「允许访问所有文件」。")
                    .setCancelable(true)
                    .setPositiveButton("去开启", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            openAllFilesSettings(activity);
                        }
                    })
                    .setNegativeButton("以后再说", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private static void openAllFilesSettings(Activity activity) {
        // 优先只跳到本应用的这一页；部分 ROM 不支持时退回总列表
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
            return;
        } catch (Throwable ignored) {
        }
        try {
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        } catch (Throwable ignored) {
        }
    }
}
