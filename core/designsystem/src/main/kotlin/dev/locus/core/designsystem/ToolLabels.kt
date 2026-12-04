package dev.locus.core.designsystem

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.model.ToolActivity
import dev.locus.core.model.ToolLabelText
import dev.locus.core.model.ToolPhrase
import dev.locus.core.model.toolActivityOf
import dev.locus.core.model.toolLabelText
import java.util.EnumMap

/*
 * Tool steps in the app's language (docs/design/localization.md). core/model words a tool call in
 * English for the model, exports and logs ([dev.locus.core.model.toolLabel], [dev.locus.core.model.toolActivity]);
 * these word the same phrase, with the same values, from this module's strings. The English strings are
 * the core's words exactly (ToolLabelsResourcesTest).
 */

/** "Ran `ls`", "Run `ls`": [dev.locus.core.model.toolLabel] in the user's language. */
fun localizedToolLabel(resources: Resources, name: String, argumentsJson: String, done: Boolean = true): String =
    toolLabelText(name, argumentsJson, done).asString(resources)

/** [localizedToolLabel] in the composition's resources, so it follows a language change. */
@Composable
@ReadOnlyComposable
fun localizedToolLabel(name: String, argumentsJson: String, done: Boolean = true): String =
    localizedToolLabel(LocalResources.current, name, argumentsJson, done)

/** "Searching the web": [dev.locus.core.model.toolActivity] in the user's language. */
fun localizedToolActivity(resources: Resources, name: String): String = resources.getString(toolActivityOf(name).res())

/** [localizedToolActivity] as a [UiText], for text made outside a composable. */
fun toolActivityText(name: String): UiText = UiText.Res(toolActivityOf(name).res())

/** [localizedToolActivity] in the composition's resources. */
@Composable
@ReadOnlyComposable
fun localizedToolActivity(name: String): String = localizedToolActivity(LocalResources.current, name)

/** The label in the user's language: a phrase from the strings, verbatim text as it is. */
fun ToolLabelText.asString(resources: Resources): String = when (this) {
    is ToolLabelText.Verbatim -> text
    is ToolLabelText.Phrase -> {
        val id = if (done) phrase.pastRes() else phrase.presentRes()
        val values = args.toTypedArray()
        when {
            phrase.plural -> resources.getQuantityString(id, count ?: 0, *values)
            values.isEmpty() -> resources.getString(id)
            else -> resources.getString(id, *values)
        }
    }
}

/** The string (a plural for a plural phrase) for [ToolPhrase.past]. */
internal fun ToolPhrase.pastRes(): Int = phraseRes.getValue(this).past

/** The string (a plural for a plural phrase) for [ToolPhrase.present]. */
internal fun ToolPhrase.presentRes(): Int = phraseRes.getValue(this).present

/** A phrase's string (a plural for a plural phrase) in each tense. */
private class PhraseRes(val past: Int, val present: Int)

/** Every [ToolPhrase]'s strings, built once; a phrase without its strings fails here, on first use. */
private val phraseRes: Map<ToolPhrase, PhraseRes> = EnumMap<ToolPhrase, PhraseRes>(ToolPhrase::class.java).apply {
    putAll(
        listOf(
            ToolPhrase.LIST to PhraseRes(past = R.string.designsystem_tool_list_past, present = R.string.designsystem_tool_list_present),
            ToolPhrase.LIST_WORKSPACE to PhraseRes(past = R.string.designsystem_tool_list_workspace_past, present = R.string.designsystem_tool_list_workspace_present),
            ToolPhrase.READ to PhraseRes(past = R.string.designsystem_tool_read_past, present = R.string.designsystem_tool_read_present),
            ToolPhrase.LOOK_AT to PhraseRes(past = R.string.designsystem_tool_look_at_past, present = R.string.designsystem_tool_look_at_present),
            ToolPhrase.LOOK_AT_AN_IMAGE to PhraseRes(past = R.string.designsystem_tool_look_at_an_image_past, present = R.string.designsystem_tool_look_at_an_image_present),
            ToolPhrase.SEARCH_FOR to PhraseRes(past = R.string.designsystem_tool_search_for_past, present = R.string.designsystem_tool_search_for_present),
            ToolPhrase.FIND to PhraseRes(past = R.string.designsystem_tool_find_past, present = R.string.designsystem_tool_find_present),
            ToolPhrase.FIND_IN to PhraseRes(past = R.string.designsystem_tool_find_in_past, present = R.string.designsystem_tool_find_in_present),
            ToolPhrase.OUTLINE to PhraseRes(past = R.string.designsystem_tool_outline_past, present = R.string.designsystem_tool_outline_present),
            ToolPhrase.OUTLINE_WORKSPACE to PhraseRes(past = R.string.designsystem_tool_outline_workspace_past, present = R.string.designsystem_tool_outline_workspace_present),
            ToolPhrase.LOOK_AT_PROJECT to PhraseRes(past = R.string.designsystem_tool_look_at_project_past, present = R.string.designsystem_tool_look_at_project_present),
            ToolPhrase.LOOK_AT_PROJECT_WORKSPACE to PhraseRes(past = R.string.designsystem_tool_look_at_project_workspace_past, present = R.string.designsystem_tool_look_at_project_workspace_present),
            ToolPhrase.WRITE to PhraseRes(past = R.string.designsystem_tool_write_past, present = R.string.designsystem_tool_write_present),
            ToolPhrase.EDIT to PhraseRes(past = R.string.designsystem_tool_edit_past, present = R.string.designsystem_tool_edit_present),
            ToolPhrase.MOVE to PhraseRes(past = R.string.designsystem_tool_move_past, present = R.string.designsystem_tool_move_present),
            ToolPhrase.COPY to PhraseRes(past = R.string.designsystem_tool_copy_past, present = R.string.designsystem_tool_copy_present),
            ToolPhrase.DELETE to PhraseRes(past = R.string.designsystem_tool_delete_past, present = R.string.designsystem_tool_delete_present),
            ToolPhrase.SEND_FILE to PhraseRes(past = R.string.designsystem_tool_send_file_past, present = R.string.designsystem_tool_send_file_present),
            ToolPhrase.MAKE_FOLDER to PhraseRes(past = R.string.designsystem_tool_make_folder_past, present = R.string.designsystem_tool_make_folder_present),
            ToolPhrase.OPEN to PhraseRes(past = R.string.designsystem_tool_open_past, present = R.string.designsystem_tool_open_present),
            ToolPhrase.OPEN_NEW_TAB to PhraseRes(past = R.string.designsystem_tool_open_new_tab_past, present = R.string.designsystem_tool_open_new_tab_present),
            ToolPhrase.LOOK_FOR_ON_PAGE to PhraseRes(past = R.string.designsystem_tool_look_for_on_page_past, present = R.string.designsystem_tool_look_for_on_page_present),
            ToolPhrase.LOOK_AT_PAGE to PhraseRes(past = R.string.designsystem_tool_look_at_page_past, present = R.string.designsystem_tool_look_at_page_present),
            ToolPhrase.FILL_FORM to PhraseRes(past = R.string.designsystem_tool_fill_form_past, present = R.string.designsystem_tool_fill_form_present),
            ToolPhrase.WAIT_FOR to PhraseRes(past = R.string.designsystem_tool_wait_for_past, present = R.string.designsystem_tool_wait_for_present),
            ToolPhrase.WAIT_FOR_GONE to PhraseRes(past = R.string.designsystem_tool_wait_for_gone_past, present = R.string.designsystem_tool_wait_for_gone_present),
            ToolPhrase.WAIT_SECONDS to PhraseRes(past = R.string.designsystem_tool_wait_seconds_past, present = R.string.designsystem_tool_wait_seconds_present),
            ToolPhrase.WAIT_MOMENT to PhraseRes(past = R.string.designsystem_tool_wait_moment_past, present = R.string.designsystem_tool_wait_moment_present),
            ToolPhrase.SWITCH_TAB to PhraseRes(past = R.string.designsystem_tool_switch_tab_past, present = R.string.designsystem_tool_switch_tab_present),
            ToolPhrase.CLOSE_TAB to PhraseRes(past = R.string.designsystem_tool_close_tab_past, present = R.string.designsystem_tool_close_tab_present),
            ToolPhrase.CHECK_TABS to PhraseRes(past = R.string.designsystem_tool_check_tabs_past, present = R.string.designsystem_tool_check_tabs_present),
            ToolPhrase.DIALOG_ACCEPT to PhraseRes(past = R.string.designsystem_tool_dialog_accept_past, present = R.string.designsystem_tool_dialog_accept_present),
            ToolPhrase.DIALOG_CANCEL to PhraseRes(past = R.string.designsystem_tool_dialog_cancel_past, present = R.string.designsystem_tool_dialog_cancel_present),
            ToolPhrase.UPLOAD to PhraseRes(past = R.string.designsystem_tool_upload_past, present = R.string.designsystem_tool_upload_present),
            ToolPhrase.UPLOAD_FILES to PhraseRes(past = R.string.designsystem_tool_upload_files_past, present = R.string.designsystem_tool_upload_files_present),
            ToolPhrase.SAVE_PAGE_SCREENSHOT to PhraseRes(past = R.string.designsystem_tool_save_page_screenshot_past, present = R.string.designsystem_tool_save_page_screenshot_present),
            ToolPhrase.SAVE_PAGE_ARCHIVE to PhraseRes(past = R.string.designsystem_tool_save_page_archive_past, present = R.string.designsystem_tool_save_page_archive_present),
            ToolPhrase.SAVE_PAGE_MARKDOWN to PhraseRes(past = R.string.designsystem_tool_save_page_markdown_past, present = R.string.designsystem_tool_save_page_markdown_present),
            ToolPhrase.SAVE_PAGE_FILE to PhraseRes(past = R.string.designsystem_tool_save_page_file_past, present = R.string.designsystem_tool_save_page_file_present),
            ToolPhrase.CHECK_PAGE_LOGS to PhraseRes(past = R.string.designsystem_tool_check_page_logs_past, present = R.string.designsystem_tool_check_page_logs_present),
            ToolPhrase.READ_PAGE to PhraseRes(past = R.string.designsystem_tool_read_page_past, present = R.string.designsystem_tool_read_page_present),
            ToolPhrase.CLICK to PhraseRes(past = R.string.designsystem_tool_click_past, present = R.string.designsystem_tool_click_present),
            ToolPhrase.TYPE to PhraseRes(past = R.string.designsystem_tool_type_past, present = R.string.designsystem_tool_type_present),
            ToolPhrase.CHOOSE to PhraseRes(past = R.string.designsystem_tool_choose_past, present = R.string.designsystem_tool_choose_present),
            ToolPhrase.PRESS to PhraseRes(past = R.string.designsystem_tool_press_past, present = R.string.designsystem_tool_press_present),
            ToolPhrase.SCROLL to PhraseRes(past = R.string.designsystem_tool_scroll_past, present = R.string.designsystem_tool_scroll_present),
            ToolPhrase.SCROLL_UP to PhraseRes(past = R.string.designsystem_tool_scroll_up_past, present = R.string.designsystem_tool_scroll_up_present),
            ToolPhrase.SCROLL_DOWN to PhraseRes(past = R.string.designsystem_tool_scroll_down_past, present = R.string.designsystem_tool_scroll_down_present),
            ToolPhrase.SCROLL_LEFT to PhraseRes(past = R.string.designsystem_tool_scroll_left_past, present = R.string.designsystem_tool_scroll_left_present),
            ToolPhrase.SCROLL_RIGHT to PhraseRes(past = R.string.designsystem_tool_scroll_right_past, present = R.string.designsystem_tool_scroll_right_present),
            ToolPhrase.GO_BACK to PhraseRes(past = R.string.designsystem_tool_go_back_past, present = R.string.designsystem_tool_go_back_present),
            ToolPhrase.BROWSER_TAKEOVER to PhraseRes(past = R.string.designsystem_tool_browser_takeover_past, present = R.string.designsystem_tool_browser_takeover_present),
            ToolPhrase.FILL_LOGIN to PhraseRes(past = R.string.designsystem_tool_fill_login_past, present = R.string.designsystem_tool_fill_login_present),
            ToolPhrase.FILL_LOGIN_THIS_SITE to PhraseRes(past = R.string.designsystem_tool_fill_login_this_site_past, present = R.string.designsystem_tool_fill_login_this_site_present),
            ToolPhrase.ASK_USER to PhraseRes(past = R.string.designsystem_tool_ask_user_past, present = R.string.designsystem_tool_ask_user_present),
            ToolPhrase.TASK_BUDGET_PAUSED to PhraseRes(past = R.string.designsystem_tool_task_budget_paused_past, present = R.string.designsystem_tool_task_budget_paused_present),
            ToolPhrase.TASK_BUDGET to PhraseRes(past = R.string.designsystem_tool_task_budget_past, present = R.string.designsystem_tool_task_budget_present),
            ToolPhrase.PROJECT_RULE to PhraseRes(past = R.string.designsystem_tool_project_rule_past, present = R.string.designsystem_tool_project_rule_present),
            ToolPhrase.RUN_COMMAND to PhraseRes(past = R.string.designsystem_tool_run_command_past, present = R.string.designsystem_tool_run_command_present),
            ToolPhrase.REMEMBER to PhraseRes(past = R.string.designsystem_tool_remember_past, present = R.string.designsystem_tool_remember_present),
            ToolPhrase.RECALL to PhraseRes(past = R.string.designsystem_tool_recall_past, present = R.string.designsystem_tool_recall_present),
            ToolPhrase.SEARCH_MEMORY to PhraseRes(past = R.string.designsystem_tool_search_memory_past, present = R.string.designsystem_tool_search_memory_present),
            ToolPhrase.FORGET to PhraseRes(past = R.string.designsystem_tool_forget_past, present = R.string.designsystem_tool_forget_present),
            ToolPhrase.USE_SKILL to PhraseRes(past = R.string.designsystem_tool_use_skill_past, present = R.string.designsystem_tool_use_skill_present),
            ToolPhrase.READ_SKILL_FILE to PhraseRes(past = R.string.designsystem_tool_read_skill_file_past, present = R.string.designsystem_tool_read_skill_file_present),
            ToolPhrase.DRAFT_SKILL to PhraseRes(past = R.string.designsystem_tool_draft_skill_past, present = R.string.designsystem_tool_draft_skill_present),
            ToolPhrase.DRAFT_CONNECTOR to PhraseRes(past = R.string.designsystem_tool_draft_connector_past, present = R.string.designsystem_tool_draft_connector_present),
            ToolPhrase.DRAFT_PROVIDER to PhraseRes(past = R.string.designsystem_tool_draft_provider_past, present = R.string.designsystem_tool_draft_provider_present),
            ToolPhrase.DRAFT_PROVIDER_UNNAMED to PhraseRes(past = R.string.designsystem_tool_draft_provider_unnamed_past, present = R.string.designsystem_tool_draft_provider_unnamed_present),
            ToolPhrase.DRAFT_EVENT to PhraseRes(past = R.string.designsystem_tool_draft_event_past, present = R.string.designsystem_tool_draft_event_present),
            ToolPhrase.OPEN_CLOCK to PhraseRes(past = R.string.designsystem_tool_open_clock_past, present = R.string.designsystem_tool_open_clock_present),
            ToolPhrase.DRAFT_EMAIL to PhraseRes(past = R.string.designsystem_tool_draft_email_past, present = R.string.designsystem_tool_draft_email_present),
            ToolPhrase.DRAFT_SMS to PhraseRes(past = R.string.designsystem_tool_draft_sms_past, present = R.string.designsystem_tool_draft_sms_present),
            ToolPhrase.OPEN_DIALER to PhraseRes(past = R.string.designsystem_tool_open_dialer_past, present = R.string.designsystem_tool_open_dialer_present),
            ToolPhrase.OPEN_MAP to PhraseRes(past = R.string.designsystem_tool_open_map_past, present = R.string.designsystem_tool_open_map_present),
            ToolPhrase.OPEN_SHARE_SHEET to PhraseRes(past = R.string.designsystem_tool_open_share_sheet_past, present = R.string.designsystem_tool_open_share_sheet_present),
            ToolPhrase.READ_CALENDAR to PhraseRes(past = R.string.designsystem_tool_read_calendar_past, present = R.string.designsystem_tool_read_calendar_present),
            ToolPhrase.READ_CALENDAR_DAYS to PhraseRes(past = R.string.designsystem_tool_read_calendar_days_past, present = R.string.designsystem_tool_read_calendar_days_present),
            ToolPhrase.PICK_CONTACT to PhraseRes(past = R.string.designsystem_tool_pick_contact_past, present = R.string.designsystem_tool_pick_contact_present),
            ToolPhrase.PICK_PHOTOS to PhraseRes(past = R.string.designsystem_tool_pick_photos_past, present = R.string.designsystem_tool_pick_photos_present),
            ToolPhrase.ADD_TO_CALENDAR to PhraseRes(past = R.string.designsystem_tool_add_to_calendar_past, present = R.string.designsystem_tool_add_to_calendar_present),
            ToolPhrase.CHANGE_EVENT to PhraseRes(past = R.string.designsystem_tool_change_event_past, present = R.string.designsystem_tool_change_event_present),
            ToolPhrase.DELETE_EVENT to PhraseRes(past = R.string.designsystem_tool_delete_event_past, present = R.string.designsystem_tool_delete_event_present),
            ToolPhrase.SET_REMINDER to PhraseRes(past = R.string.designsystem_tool_set_reminder_past, present = R.string.designsystem_tool_set_reminder_present),
            ToolPhrase.CHECK_REMINDERS to PhraseRes(past = R.string.designsystem_tool_check_reminders_past, present = R.string.designsystem_tool_check_reminders_present),
            ToolPhrase.CANCEL_REMINDER to PhraseRes(past = R.string.designsystem_tool_cancel_reminder_past, present = R.string.designsystem_tool_cancel_reminder_present),
            ToolPhrase.NEW_CONTACT to PhraseRes(past = R.string.designsystem_tool_new_contact_past, present = R.string.designsystem_tool_new_contact_present),
            ToolPhrase.OFFER_SAVE to PhraseRes(past = R.string.designsystem_tool_offer_save_past, present = R.string.designsystem_tool_offer_save_present),
            ToolPhrase.COPY_TO_CLIPBOARD to PhraseRes(past = R.string.designsystem_tool_copy_to_clipboard_past, present = R.string.designsystem_tool_copy_to_clipboard_present),
            ToolPhrase.START_SERVICE to PhraseRes(past = R.string.designsystem_tool_start_service_past, present = R.string.designsystem_tool_start_service_present),
            ToolPhrase.STOP_SERVICE to PhraseRes(past = R.string.designsystem_tool_stop_service_past, present = R.string.designsystem_tool_stop_service_present),
            ToolPhrase.CHECK_SERVICES to PhraseRes(past = R.string.designsystem_tool_check_services_past, present = R.string.designsystem_tool_check_services_present),
            ToolPhrase.READ_SERVICE_LOG to PhraseRes(past = R.string.designsystem_tool_read_service_log_past, present = R.string.designsystem_tool_read_service_log_present),
            ToolPhrase.GIT_CHANGES to PhraseRes(past = R.string.designsystem_tool_git_changes_past, present = R.string.designsystem_tool_git_changes_present),
            ToolPhrase.GIT_CHANGES_TO to PhraseRes(past = R.string.designsystem_tool_git_changes_to_past, present = R.string.designsystem_tool_git_changes_to_present),
            ToolPhrase.GIT_LOG to PhraseRes(past = R.string.designsystem_tool_git_log_past, present = R.string.designsystem_tool_git_log_present),
            ToolPhrase.GIT_SHOW to PhraseRes(past = R.string.designsystem_tool_git_show_past, present = R.string.designsystem_tool_git_show_present),
            ToolPhrase.GIT_BRANCHES to PhraseRes(past = R.string.designsystem_tool_git_branches_past, present = R.string.designsystem_tool_git_branches_present),
            ToolPhrase.GIT_BLAME to PhraseRes(past = R.string.designsystem_tool_git_blame_past, present = R.string.designsystem_tool_git_blame_present),
            ToolPhrase.GIT_STATUS to PhraseRes(past = R.string.designsystem_tool_git_status_past, present = R.string.designsystem_tool_git_status_present),
            ToolPhrase.COMMIT to PhraseRes(past = R.string.designsystem_tool_commit_past, present = R.string.designsystem_tool_commit_present),
            ToolPhrase.WEB_SEARCH to PhraseRes(past = R.string.designsystem_tool_web_search_past, present = R.string.designsystem_tool_web_search_present),
            ToolPhrase.WEATHER to PhraseRes(past = R.string.designsystem_tool_weather_past, present = R.string.designsystem_tool_weather_present),
            ToolPhrase.WIKIPEDIA to PhraseRes(past = R.string.designsystem_tool_wikipedia_past, present = R.string.designsystem_tool_wikipedia_present),
            ToolPhrase.FETCH to PhraseRes(past = R.string.designsystem_tool_fetch_past, present = R.string.designsystem_tool_fetch_present),
            ToolPhrase.SSH_RUN to PhraseRes(past = R.string.designsystem_tool_ssh_run_past, present = R.string.designsystem_tool_ssh_run_present),
            ToolPhrase.SSH_JOB_START to PhraseRes(past = R.string.designsystem_tool_ssh_job_start_past, present = R.string.designsystem_tool_ssh_job_start_present),
            ToolPhrase.SSH_JOB_STATUS to PhraseRes(past = R.string.designsystem_tool_ssh_job_status_past, present = R.string.designsystem_tool_ssh_job_status_present),
            ToolPhrase.SSH_JOBS_STATUS to PhraseRes(past = R.string.designsystem_tool_ssh_jobs_status_past, present = R.string.designsystem_tool_ssh_jobs_status_present),
            ToolPhrase.SSH_JOB_STOP to PhraseRes(past = R.string.designsystem_tool_ssh_job_stop_past, present = R.string.designsystem_tool_ssh_job_stop_present),
            ToolPhrase.GITHUB_REPOS to PhraseRes(past = R.string.designsystem_tool_github_repos_past, present = R.string.designsystem_tool_github_repos_present),
            ToolPhrase.GITHUB_ISSUE to PhraseRes(past = R.string.designsystem_tool_github_issue_past, present = R.string.designsystem_tool_github_issue_present),
            ToolPhrase.GITHUB_ISSUES to PhraseRes(past = R.string.designsystem_tool_github_issues_past, present = R.string.designsystem_tool_github_issues_present),
            ToolPhrase.GITHUB_CREATE_ISSUE to PhraseRes(past = R.string.designsystem_tool_github_create_issue_past, present = R.string.designsystem_tool_github_create_issue_present),
            ToolPhrase.GITHUB_COMMENT to PhraseRes(past = R.string.designsystem_tool_github_comment_past, present = R.string.designsystem_tool_github_comment_present),
            ToolPhrase.EMAIL_REPLY to PhraseRes(past = R.string.designsystem_tool_email_reply_past, present = R.string.designsystem_tool_email_reply_present),
            ToolPhrase.EMAIL_SEND to PhraseRes(past = R.string.designsystem_tool_email_send_past, present = R.string.designsystem_tool_email_send_present),
            ToolPhrase.EMAIL_CHECK to PhraseRes(past = R.string.designsystem_tool_email_check_past, present = R.string.designsystem_tool_email_check_present),
            ToolPhrase.EMAIL_CHECK_UNREAD to PhraseRes(past = R.string.designsystem_tool_email_check_unread_past, present = R.string.designsystem_tool_email_check_unread_present),
            ToolPhrase.EMAIL_CHECK_INBOX to PhraseRes(past = R.string.designsystem_tool_email_check_inbox_past, present = R.string.designsystem_tool_email_check_inbox_present),
            ToolPhrase.EMAIL_CHECK_UNREAD_INBOX to PhraseRes(past = R.string.designsystem_tool_email_check_unread_inbox_past, present = R.string.designsystem_tool_email_check_unread_inbox_present),
            ToolPhrase.EMAIL_READ to PhraseRes(past = R.string.designsystem_tool_email_read_past, present = R.string.designsystem_tool_email_read_present),
            ToolPhrase.VERCEL_PROJECTS to PhraseRes(past = R.string.designsystem_tool_vercel_projects_past, present = R.string.designsystem_tool_vercel_projects_present),
            ToolPhrase.VERCEL_DEPLOYMENT to PhraseRes(past = R.string.designsystem_tool_vercel_deployment_past, present = R.string.designsystem_tool_vercel_deployment_present),
            ToolPhrase.VERCEL_DEPLOYMENTS to PhraseRes(past = R.string.designsystem_tool_vercel_deployments_past, present = R.string.designsystem_tool_vercel_deployments_present),
            ToolPhrase.VERCEL_DEPLOYMENTS_OF to PhraseRes(past = R.string.designsystem_tool_vercel_deployments_of_past, present = R.string.designsystem_tool_vercel_deployments_of_present),
            ToolPhrase.VERCEL_DEPLOY to PhraseRes(past = R.string.designsystem_tool_vercel_deploy_past, present = R.string.designsystem_tool_vercel_deploy_present),
            ToolPhrase.VERCEL_DEPLOY_PRODUCTION to PhraseRes(past = R.string.designsystem_tool_vercel_deploy_production_past, present = R.string.designsystem_tool_vercel_deploy_production_present),
            ToolPhrase.ENV_VARIABLES to PhraseRes(past = R.string.designsystem_tool_env_variables_past, present = R.string.designsystem_tool_env_variables_present),
            ToolPhrase.VERCEL_ENV_SET to PhraseRes(past = R.string.designsystem_tool_vercel_env_set_past, present = R.string.designsystem_tool_vercel_env_set_present),
            ToolPhrase.NETLIFY_SITES to PhraseRes(past = R.string.designsystem_tool_netlify_sites_past, present = R.string.designsystem_tool_netlify_sites_present),
            ToolPhrase.NETLIFY_DEPLOY_CHECK to PhraseRes(past = R.string.designsystem_tool_netlify_deploy_check_past, present = R.string.designsystem_tool_netlify_deploy_check_present),
            ToolPhrase.DEPLOYS_OF to PhraseRes(past = R.string.designsystem_tool_deploys_of_past, present = R.string.designsystem_tool_deploys_of_present),
            ToolPhrase.NETLIFY_DEPLOY to PhraseRes(past = R.string.designsystem_tool_netlify_deploy_past, present = R.string.designsystem_tool_netlify_deploy_present),
            ToolPhrase.NETLIFY_DEPLOY_PRODUCTION to PhraseRes(past = R.string.designsystem_tool_netlify_deploy_production_past, present = R.string.designsystem_tool_netlify_deploy_production_present),
            ToolPhrase.NETLIFY_ENV_SET to PhraseRes(past = R.string.designsystem_tool_netlify_env_set_past, present = R.string.designsystem_tool_netlify_env_set_present),
            ToolPhrase.CLOUDFLARE_ZONES to PhraseRes(past = R.string.designsystem_tool_cloudflare_zones_past, present = R.string.designsystem_tool_cloudflare_zones_present),
            ToolPhrase.DNS_RECORDS to PhraseRes(past = R.string.designsystem_tool_dns_records_past, present = R.string.designsystem_tool_dns_records_present),
            ToolPhrase.DNS_SET to PhraseRes(past = R.string.designsystem_tool_dns_set_past, present = R.string.designsystem_tool_dns_set_present),
            ToolPhrase.DNS_DELETE to PhraseRes(past = R.string.designsystem_tool_dns_delete_past, present = R.string.designsystem_tool_dns_delete_present),
            ToolPhrase.PAGES_PROJECT to PhraseRes(past = R.string.designsystem_tool_pages_project_past, present = R.string.designsystem_tool_pages_project_present),
            ToolPhrase.PAGES_PROJECTS to PhraseRes(past = R.string.designsystem_tool_pages_projects_past, present = R.string.designsystem_tool_pages_projects_present),
            ToolPhrase.PAGES_DEPLOY to PhraseRes(past = R.string.designsystem_tool_pages_deploy_past, present = R.string.designsystem_tool_pages_deploy_present),
            ToolPhrase.CLOUDFLARE_PUBLISH to PhraseRes(past = R.string.designsystem_tool_cloudflare_publish_past, present = R.string.designsystem_tool_cloudflare_publish_present),
            ToolPhrase.SUPABASE_PROJECTS to PhraseRes(past = R.string.designsystem_tool_supabase_projects_past, present = R.string.designsystem_tool_supabase_projects_present),
            ToolPhrase.SUPABASE_QUERY to PhraseRes(past = R.string.designsystem_tool_supabase_query_past, present = R.string.designsystem_tool_supabase_query_present),
            ToolPhrase.SUPABASE_SQL to PhraseRes(past = R.string.designsystem_tool_supabase_sql_past, present = R.string.designsystem_tool_supabase_sql_present),
            ToolPhrase.SUPABASE_FUNCTIONS to PhraseRes(past = R.string.designsystem_tool_supabase_functions_past, present = R.string.designsystem_tool_supabase_functions_present),
            ToolPhrase.SUPABASE_FUNCTION_DEPLOY to PhraseRes(past = R.string.designsystem_tool_supabase_function_deploy_past, present = R.string.designsystem_tool_supabase_function_deploy_present),
            ToolPhrase.SUPABASE_API_KEYS to PhraseRes(past = R.string.designsystem_tool_supabase_api_keys_past, present = R.string.designsystem_tool_supabase_api_keys_present),
            ToolPhrase.SUPABASE_BRANCHES to PhraseRes(past = R.string.designsystem_tool_supabase_branches_past, present = R.string.designsystem_tool_supabase_branches_present),
            ToolPhrase.RENDER_SERVICES to PhraseRes(past = R.string.designsystem_tool_render_services_past, present = R.string.designsystem_tool_render_services_present),
            ToolPhrase.RENDER_DEPLOY_CHECK to PhraseRes(past = R.string.designsystem_tool_render_deploy_check_past, present = R.string.designsystem_tool_render_deploy_check_present),
            ToolPhrase.RENDER_DEPLOY to PhraseRes(past = R.string.designsystem_tool_render_deploy_past, present = R.string.designsystem_tool_render_deploy_present),
            ToolPhrase.RENDER_LOGS to PhraseRes(past = R.string.designsystem_tool_render_logs_past, present = R.string.designsystem_tool_render_logs_present),
            ToolPhrase.RENDER_LOGS_TYPE to PhraseRes(past = R.string.designsystem_tool_render_logs_type_past, present = R.string.designsystem_tool_render_logs_type_present),
            ToolPhrase.RENDER_ENV_SET to PhraseRes(past = R.string.designsystem_tool_render_env_set_past, present = R.string.designsystem_tool_render_env_set_present),
            ToolPhrase.RENDER_RESUME to PhraseRes(past = R.string.designsystem_tool_render_resume_past, present = R.string.designsystem_tool_render_resume_present),
            ToolPhrase.RENDER_SUSPEND to PhraseRes(past = R.string.designsystem_tool_render_suspend_past, present = R.string.designsystem_tool_render_suspend_present),
            ToolPhrase.NOTIFY to PhraseRes(past = R.string.designsystem_tool_notify_past, present = R.string.designsystem_tool_notify_present),
            ToolPhrase.SEARCH_CHATS to PhraseRes(past = R.string.designsystem_tool_search_chats_past, present = R.string.designsystem_tool_search_chats_present),
            ToolPhrase.RECENT_CHATS to PhraseRes(past = R.string.designsystem_tool_recent_chats_past, present = R.string.designsystem_tool_recent_chats_present),
            ToolPhrase.READ_CHAT to PhraseRes(past = R.string.designsystem_tool_read_chat_past, present = R.string.designsystem_tool_read_chat_present),
            ToolPhrase.SSH_HOSTS to PhraseRes(past = R.string.designsystem_tool_ssh_hosts_past, present = R.string.designsystem_tool_ssh_hosts_present),
            ToolPhrase.SFTP_DOWNLOAD to PhraseRes(past = R.string.designsystem_tool_sftp_download_past, present = R.string.designsystem_tool_sftp_download_present),
            ToolPhrase.SFTP_UPLOAD to PhraseRes(past = R.string.designsystem_tool_sftp_upload_past, present = R.string.designsystem_tool_sftp_upload_present),
            ToolPhrase.FIND_TOOLS to PhraseRes(past = R.string.designsystem_tool_find_tools_past, present = R.string.designsystem_tool_find_tools_present),
            ToolPhrase.RUN_TOOL to PhraseRes(past = R.string.designsystem_tool_run_tool_past, present = R.string.designsystem_tool_run_tool_present),
            ToolPhrase.LIST_CONNECTOR_TOOLS to PhraseRes(past = R.string.designsystem_tool_list_connector_tools_past, present = R.string.designsystem_tool_list_connector_tools_present),
            ToolPhrase.ASK_HELPER to PhraseRes(past = R.string.designsystem_tool_ask_helper_past, present = R.string.designsystem_tool_ask_helper_present),
            ToolPhrase.ASK_HELPER_BACKGROUND to PhraseRes(past = R.string.designsystem_tool_ask_helper_background_past, present = R.string.designsystem_tool_ask_helper_background_present),
            ToolPhrase.ASK_A_HELPER to PhraseRes(past = R.string.designsystem_tool_ask_a_helper_past, present = R.string.designsystem_tool_ask_a_helper_present),
            ToolPhrase.ASK_A_HELPER_BACKGROUND to PhraseRes(past = R.string.designsystem_tool_ask_a_helper_background_past, present = R.string.designsystem_tool_ask_a_helper_background_present),
            ToolPhrase.CONTINUE_HELPER to PhraseRes(past = R.string.designsystem_tool_continue_helper_past, present = R.string.designsystem_tool_continue_helper_present),
            ToolPhrase.CONTINUE_HELPER_BACKGROUND to PhraseRes(past = R.string.designsystem_tool_continue_helper_background_past, present = R.string.designsystem_tool_continue_helper_background_present),
            ToolPhrase.CONTINUE_A_HELPER to PhraseRes(past = R.string.designsystem_tool_continue_a_helper_past, present = R.string.designsystem_tool_continue_a_helper_present),
            ToolPhrase.CONTINUE_A_HELPER_BACKGROUND to PhraseRes(past = R.string.designsystem_tool_continue_a_helper_background_past, present = R.string.designsystem_tool_continue_a_helper_background_present),
            ToolPhrase.WAIT_HELPERS to PhraseRes(past = R.string.designsystem_tool_wait_helpers_past, present = R.string.designsystem_tool_wait_helpers_present),
            ToolPhrase.CHECK_HELPER to PhraseRes(past = R.string.designsystem_tool_check_helper_past, present = R.string.designsystem_tool_check_helper_present),
            ToolPhrase.STOP_HELPER to PhraseRes(past = R.string.designsystem_tool_stop_helper_past, present = R.string.designsystem_tool_stop_helper_present),
            ToolPhrase.DRAFT_HELPER to PhraseRes(past = R.string.designsystem_tool_draft_helper_past, present = R.string.designsystem_tool_draft_helper_present),
            ToolPhrase.LOOK_AT_IMAGES to PhraseRes(past = R.plurals.designsystem_tool_look_at_images_past, present = R.plurals.designsystem_tool_look_at_images_present),
            ToolPhrase.EDIT_CHANGES to PhraseRes(past = R.plurals.designsystem_tool_edit_changes_past, present = R.plurals.designsystem_tool_edit_changes_present),
            ToolPhrase.FILL_FIELDS to PhraseRes(past = R.plurals.designsystem_tool_fill_fields_past, present = R.plurals.designsystem_tool_fill_fields_present),
        ),
    )
    check(size == ToolPhrase.entries.size) { "No strings for ${ToolPhrase.entries - keys}" }
}

/** The string for [ToolActivity.english]. */
internal fun ToolActivity.res(): Int = activityRes.getValue(this)

/** Every [ToolActivity]'s string, built once; an activity without its string fails here, on first use. */
private val activityRes: Map<ToolActivity, Int> = EnumMap<ToolActivity, Int>(ToolActivity::class.java).apply {
    putAll(
        listOf(
            ToolActivity.FINDING_TOOL to R.string.designsystem_tool_activity_finding_tool,
            ToolActivity.USING_TOOL to R.string.designsystem_tool_activity_using_tool,
            ToolActivity.CALLING_CONNECTOR to R.string.designsystem_tool_activity_calling_connector,
            ToolActivity.SEARCHING_WEB to R.string.designsystem_tool_activity_searching_web,
            ToolActivity.READING_PAGE to R.string.designsystem_tool_activity_reading_page,
            ToolActivity.CHECKING_WEATHER to R.string.designsystem_tool_activity_checking_weather,
            ToolActivity.WIKIPEDIA to R.string.designsystem_tool_activity_wikipedia,
            ToolActivity.BROWSING to R.string.designsystem_tool_activity_browsing,
            ToolActivity.RUNNING_COMMAND to R.string.designsystem_tool_activity_running_command,
            ToolActivity.CHECKING_CHANGES to R.string.designsystem_tool_activity_checking_changes,
            ToolActivity.COMMITTING to R.string.designsystem_tool_activity_committing,
            ToolActivity.SEARCHING_FILES to R.string.designsystem_tool_activity_searching_files,
            ToolActivity.READING_CODE to R.string.designsystem_tool_activity_reading_code,
            ToolActivity.REMOTE_MACHINE to R.string.designsystem_tool_activity_remote_machine,
            ToolActivity.CHECKING_MEMORY to R.string.designsystem_tool_activity_checking_memory,
            ToolActivity.USING_SKILL to R.string.designsystem_tool_activity_using_skill,
            ToolActivity.CHECKING_CALENDAR to R.string.designsystem_tool_activity_checking_calendar,
            ToolActivity.PICKING_CONTACT to R.string.designsystem_tool_activity_picking_contact,
            ToolActivity.PICKING_PHOTOS to R.string.designsystem_tool_activity_picking_photos,
            ToolActivity.UPDATING_CALENDAR to R.string.designsystem_tool_activity_updating_calendar,
            ToolActivity.REMINDERS to R.string.designsystem_tool_activity_reminders,
            ToolActivity.PICKING_SAVE_PLACE to R.string.designsystem_tool_activity_picking_save_place,
            ToolActivity.COPYING to R.string.designsystem_tool_activity_copying,
            ToolActivity.OPENING_APP to R.string.designsystem_tool_activity_opening_app,
            ToolActivity.GITHUB to R.string.designsystem_tool_activity_github,
            ToolActivity.EMAIL to R.string.designsystem_tool_activity_email,
            ToolActivity.VERCEL to R.string.designsystem_tool_activity_vercel,
            ToolActivity.NETLIFY to R.string.designsystem_tool_activity_netlify,
            ToolActivity.CLOUDFLARE to R.string.designsystem_tool_activity_cloudflare,
            ToolActivity.SUPABASE to R.string.designsystem_tool_activity_supabase,
            ToolActivity.RENDER to R.string.designsystem_tool_activity_render,
            ToolActivity.WAITING_FOR_ANSWER to R.string.designsystem_tool_activity_waiting_for_answer,
            ToolActivity.HELPERS to R.string.designsystem_tool_activity_helpers,
            ToolActivity.FILES to R.string.designsystem_tool_activity_files,
        ),
    )
    check(size == ToolActivity.entries.size) { "No string for ${ToolActivity.entries - keys}" }
}
