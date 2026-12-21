package store

import "context"

// ScheduledChat 表示本人可见的一个定时任务。时间为 Unix 秒，版本从 1 开始。
type ScheduledChat struct {
	ID       string `json:"id"`
	Due      int64  `json:"due"`
	Revision int64  `json:"revision"`
	Kind     string `json:"kind"`
	Body     string `json:"body"`
	Media    string `json:"media"`
}

// ScheduleChange 创建后只允许更改时间，改期和取消必须携带预览版本。
type ScheduleChange struct {
	ID       string `json:"id"`
	Couple   string `json:"couple"`
	Action   string `json:"action"`
	Revision int64  `json:"revision"`
	Due      int64  `json:"due"`
	Kind     string `json:"kind"`
	Body     string `json:"body"`
	Media    string `json:"media"`
}

// Scheduled 只在当前账号的配对事务中读写，返回的附件路径在成功提交后清理。
type Scheduled interface {
	Schedules(context.Context) ([]ScheduledChat, error)
	ChangeSchedule(context.Context, ScheduleChange) ([]string, error)
}
