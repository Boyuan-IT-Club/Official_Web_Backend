-- Disposable CI database, with the same IDs as contracts/r6/evaluation-snapshots.json.
-- The runner generates a new password and sets @fixture_hash on this connection.
INSERT INTO `user` (user_id, username, password, name, email) VALUES
    (19931008, 'ci-snapshot-a', @fixture_hash, 'A', 'a@example.invalid'),
    (19931009, 'ci-snapshot-b', @fixture_hash, 'B', 'b@example.invalid');
INSERT INTO user_role (user_id, role_id)
SELECT u.user_id, r.role_id FROM `user` u CROSS JOIN role r
WHERE r.role_code = 'INTERVIEWER' AND u.user_id IN (19931008, 19931009);
INSERT INTO recruitment_cycle (cycle_id, cycle_name, start_date, end_date, academic_year, status)
VALUES (19931006, 'CI snapshot rollback', '2099-01-01', '2099-01-31', '2099-2100', 1);
INSERT INTO resume (resume_id, user_id, cycle_id, status) VALUES (19931007, 19931009, 19931006, 3);
INSERT INTO interview_schedule (schedule_id, resume_id, user_id, cycle_id, status)
VALUES (19931007, 19931007, 19931009, 19931006, 1);
INSERT INTO collab_doc (doc_name, cycle_id) VALUES ('eval-board:19931006', 19931006);
INSERT INTO interview_evaluation (schedule_id, cycle_id, resume_id, contributors, last_edited_by, status, version)
VALUES (19931007, 19931006, 19931007, JSON_ARRAY(19931009), 19931009, 1, 7);
