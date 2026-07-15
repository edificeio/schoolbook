package fr.wseduc.schoolbook.service.impl;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import io.vertx.core.eventbus.Message;
import org.entcore.common.sql.Sql;
import org.entcore.common.sql.SqlResult;
import org.entcore.common.sql.SqlStatementsBuilder;
import org.entcore.common.user.UserInfos;

import fr.wseduc.schoolbook.SchoolBook;
import fr.wseduc.schoolbook.service.WordFilters;
import fr.wseduc.schoolbook.service.WordService;
import fr.wseduc.webutils.Either;
import io.vertx.core.Handler;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import org.entcore.common.utils.StringUtils;

public class WordServiceImpl implements WordService {
	private final Sql sql;
	private final String schema;
	private static final Logger log = LoggerFactory.getLogger(WordServiceImpl.class);

	public WordServiceImpl() {
		sql = Sql.getInstance();
		schema = SchoolBook.SCHEMA + ".";
	}

	@Override
	public void publish(final JsonObject word, final UserInfos user,
			final Handler<Either<String, JsonObject>> handler) {

		final JsonArray usersJa = word.getJsonArray("globalUsers");
		final String queryNewWordId = "SELECT nextval('" + schema + "word_id_seq') as id";
		sql.raw(queryNewWordId, SqlResult.validUniqueResultHandler(new Handler<Either<String, JsonObject>>() {
			@Override
			public void handle(Either<String, JsonObject> event) {
				if (event.isRight()) {
					final Long wordId = event.right().getValue().getLong("id");
					final SqlStatementsBuilder s = new SqlStatementsBuilder();

					createWord(s, wordId, word, user);
					createUserRecipient(s, wordId, usersJa);
					sql.transaction(s.build(),
							SqlResult.validUniqueResultHandler(0, new Handler<Either<String, JsonObject>>() {
								@Override
								public void handle(Either<String, JsonObject> event) {
									if (event.isRight()) {
										handler.handle(new Either.Right<String, JsonObject>(
												new JsonObject().put("id", wordId)));
									} else {
										handler.handle(new Either.Left<String, JsonObject>(event.left().getValue()));
									}
								}
							}));
				} else {
					log.error("failure to create a word : " + event.left().getValue());
					handler.handle(new Either.Left<String, JsonObject>(event.left().getValue()));
				}
			}
		}));

	}

	private void createWord(final SqlStatementsBuilder s, final Long wordId, JsonObject word, UserInfos user) {

		final String mergeUserQuery = "SELECT " + schema + "merge_users(?,?)";
		s.prepared(mergeUserQuery, new JsonArray().add(user.getUserId()).add(user.getUsername()));

		final String query = "INSERT INTO " + schema + "word (id, title, text, reply, category, owner) " +
				"VALUES (?,?,?,?,?,?)";

		final JsonArray values = new JsonArray();
		values.add(wordId).add(word.getString("title")).add(word.getString("text"))
				.add(word.getBoolean("reply"))
				.add(word.getString("category"))
				.add(user.getUserId());
		s.prepared(query, values);
	}

	private void createUserRecipient(final SqlStatementsBuilder s, final Long wordId, JsonArray users) {
		final String mergeUserQuery = "SELECT " + schema + "merge_users(?,?)";
		final String userRecipientQuery = "INSERT INTO " + schema
				+ "word_user_recipient (word_id, user_id) VALUES (?,?)";

		for (Object user : users) {
			if (!(user instanceof JsonObject))
				continue;
			final JsonObject joUser = (JsonObject) user;
			JsonArray mergeUserValues = new JsonArray();
			JsonArray userRecipientValues = new JsonArray();
			mergeUserValues.add(joUser.getString("id")).add(joUser.getString("name"));
			userRecipientValues.add(wordId).add(joUser.getString("id"));
			s.prepared(mergeUserQuery, mergeUserValues);
			s.prepared(userRecipientQuery, userRecipientValues);
		}
	}

	@Override
	public void list(final UserInfos user, WordFilters filters, final Handler<Either<String, JsonArray>> handler) {
		final int offset = filters.getPage() * filters.getPageSize();
		//
		final List<String> groupsAndUserIds = new ArrayList<>();
		groupsAndUserIds.add(user.getUserId());
		if (user.getGroupsIds() != null) {
			groupsAndUserIds.addAll(user.getGroupsIds());
		}
		//
		String query = getWordSelect(true);
		final JsonArray values = new JsonArray();
		switch (filters.getFilter()) {
		case Any:
			query += String.format(" WHERE (ws.member_id IN %s OR w.owner=?) ",
					Sql.listPrepared(groupsAndUserIds.toArray()));
			groupsAndUserIds.forEach(id -> values.add(id));
			values.add(user.getUserId());
			break;
		case Owned:
			query += " WHERE w.owner=? ";
			values.add(user.getUserId());
			break;
		case Shared:
			query += String.format(" WHERE ws.member_id IN %s ", Sql.listPrepared(groupsAndUserIds.toArray()));
			groupsAndUserIds.forEach(id -> values.add(id));
			break;
		}
		query += " GROUP BY w.id, us.user_name,wur.total,wur.responses,wur.acks,r.recipients::jsonb ORDER BY w.sending_date DESC LIMIT ? OFFSET ?";
		values.add(filters.getPageSize()).add(offset);

		sql.prepared(query, values, SqlResult.parseShared(result -> {
			if (result.isRight()) {
				result.right().getValue().stream().forEach(elem -> {
					final JsonObject jo = (JsonObject) elem;
					if (StringUtils.isEmpty(jo.getString("recipients"))) {
						jo.put("recipients", new JsonArray());
					} else {
						jo.put("recipients", new JsonArray(jo.getString("recipients")));
					}
				});
			}
			handler.handle(result);
		}));
	}

	private String getWordSelect(boolean includeRecipients) {
		String query = "SELECT w.id, w.title, w.text, w.sending_date as sending_date, w.reply, w.category, w.owner as owner_id, us.user_name as owner_name, "
				+ " wur.total, wur.responses AS resp_number, wur.acks  AS ack_number, "//
				+ " json_agg(row_to_json(row(ws.member_id, ws.action)::" + schema + "share_tuple)) as shared, " //
				+ " array_to_json(array_agg(m_group.group_id)) as groups" //
				+ (includeRecipients ? " , r.recipients::jsonb AS recipients" : "")
				+ " FROM " + schema + "word AS w " //
				+ " INNER JOIN schoolbook.word_stats AS wur ON wur.word_id=w.id " //
				+ (includeRecipients ? (" LEFT JOIN LATERAL (" + queryLateralJoinRecipients() + ") r ON true") : "")
				+ " LEFT JOIN " + schema + "users AS us ON w.owner = us.id "//
				+ " LEFT JOIN " + schema + "word_shares as ws ON w.id=ws.resource_id "//
				+ " LEFT JOIN " + schema + "members as m_group ON ws.member_id=m_group.group_id AND m_group.group_id IS NOT NULL ";
		return query;
	}

	private String queryLateralJoinRecipients() {
		return "SELECT array_to_json(array_agg(((SELECT r FROM (SELECT rup.id AS user_id, rup.user_name AS display_name) r)))) AS recipients "
				+ " FROM " + schema + "word_user_recipient AS wure"
				+ " LEFT JOIN " + schema + "users AS rup ON rup.id = wure.user_id "
				+ " WHERE wure.word_id = w.id";
	}

	@Override
	public void listWordByRecipient(String studentId, int page, int pagingSize,
			final Handler<Either<String, JsonArray>> handler) {
		final int offset = page * pagingSize;

		final String query = "SELECT w.id, w.title, w.text, w.sending_date as sending_date, w.reply, w.category, wuo.id as owner, "
				+ "wuo.user_name as owner_name, r.responses, a.acknowledgments "
				+ "FROM " + schema + "word AS w "
				+ " INNER JOIN " + schema + "word_user_recipient AS wur ON wur.word_id=w.id "
				+ " INNER JOIN " + schema + "users AS wuo ON wuo.id = w.owner "
				+ " LEFT JOIN LATERAL (" + queryLateralJoinResponse() + ") r ON true "
				+ " LEFT JOIN LATERAL (" + queryLateralJoinAck() + ") a ON true "
				+ " WHERE wur.user_id = ? "
				+ " ORDER BY sending_date DESC" + " LIMIT ? OFFSET ?";

		final JsonArray values = new JsonArray();
		values.add(studentId).add(pagingSize).add(offset);

		sql.prepared(query, values, SqlResult.validResultHandler(handler, "responses", "acknowledgments"));
	}

	@Override
	public void wordReport(final String wordId, final Handler<Either<String, JsonObject>> handler) {
		final String query = "SELECT u.id as owner, u.user_name as owner_name, r.responses, a.acknowledgments "
				+ "FROM " + schema + "word AS w "
				+ " INNER JOIN " + schema + "word_user_recipient AS wur ON wur.word_id=w.id "
				+ " INNER JOIN " + schema + "users AS u ON u.id = wur.user_id "
				+ " LEFT JOIN LATERAL (" + queryLateralJoinResponse() + ") r ON true "
				+ " LEFT JOIN LATERAL (" + queryLateralJoinAck() + ") a ON true "
				+ " WHERE w.id = ? "
				+ " ORDER BY u.user_name ";

		final JsonArray values = new JsonArray();
		values.add(Sql.parseId(wordId));

		sql.prepared(query, values, SqlResult.validResultHandler(new Handler<Either<String, JsonArray>>() {
			@Override
			public void handle(Either<String, JsonArray> event) {
				if (event.isRight()) {
					final JsonArray report = event.right().getValue();
					final String wordQuery = getWordSelect(false) + " WHERE w.id = ? GROUP BY w.id, us.user_name,wur.total,wur.responses,wur.acks ";

					sql.prepared(wordQuery, new JsonArray().add(Sql.parseId(wordId)),
							SqlResult.parseSharedUnique(new Handler<Either<String, JsonObject>>() {
								@Override
								public void handle(Either<String, JsonObject> event) {
									if (event.isRight()) {
										final JsonObject word = event.right().getValue();

										final JsonObject result = new JsonObject();
										result.put("word", word);
										result.put("report", report);

										handler.handle(new Either.Right<String, JsonObject>(result));

									} else {
										handler.handle(event.left());
									}

								}
							}));
				} else {
					handler.handle(new Either.Left<String, JsonObject>(event.left().getValue()));
				}
			}
		}, "responses", "acknowledgments"));
	}

	@Override
	public void wordReportByUser(final UserInfos user, String wordId, final Handler<Either<String, JsonObject>> handler) {
		List<String> groupsAndUserIds = new ArrayList<>();
		groupsAndUserIds.add(user.getUserId());
		if (user.getGroupsIds() != null) {
			groupsAndUserIds.addAll(user.getGroupsIds());
		}

		List<String> recipients = new ArrayList<>();
		recipients.add(user.getUserId());
		if (user.getChildrenIds() != null) recipients.addAll(user.getChildrenIds());

		final String query =
			"SELECT DISTINCT ON (u.id, u.user_name) " +
				" u.id as owner, u.user_name as owner_name, r.responses, a.acknowledgments " +
				" FROM " + schema + "word AS w " +
				" INNER JOIN " + schema + "word_user_recipient AS wur ON wur.word_id=w.id " +
				" INNER JOIN " + schema + "users AS u ON u.id = wur.user_id " +
				" LEFT JOIN " + schema + "word_shares AS ws ON w.id = ws.resource_id" +
				" LEFT JOIN LATERAL (" + queryLateralJoinResponse() + ") r ON true " +
				" LEFT JOIN LATERAL (" + queryLateralJoinAck() + ") a ON true " +
				" WHERE w.id = ? " +
					" AND (ws.member_id IN " + Sql.listPrepared(groupsAndUserIds.toArray()) +
						" OR w.owner = ?" +
						" OR wur.user_id IN" + Sql.listPrepared(recipients.toArray()) +
					")" +
				" ORDER BY u.user_name ";

		final JsonArray values = new JsonArray()
		.add(Sql.parseId(wordId))
		.addAll(new JsonArray(groupsAndUserIds))
		.add(user.getUserId())
		.addAll(new JsonArray(recipients));

		sql.prepared(query, values, getReportHandler(wordId, handler));
	}

	private String queryLateralJoinResponse() {
		return "SELECT array_to_json(array_agg(((SELECT r FROM (SELECT res.id, res.owner, res.comment, res.modified, rup.user_name as parent_name) r)))) AS responses "
				+ " FROM " + schema + "response  AS res  INNER JOIN " + schema + "users AS rup ON rup.id = res.owner "
				+ " WHERE res.word_id = w.id AND res.student_id = wur.user_id";
	}

	private String queryLateralJoinAck() {
		return "SELECT array_to_json(array_agg(((SELECT a FROM (SELECT ack.id, ack.owner, aup.user_name as parent_name) a)))) AS acknowledgments "
				+ " FROM " + schema + "acknowledgment AS ack INNER JOIN " + schema
				+ "users AS aup ON aup.id = ack.owner " + " WHERE ack.word_id = w.id AND ack.student_id = wur.user_id";
	}

	private final Handler<Message<JsonObject>> getReportHandler (String wordId, final Handler<Either<String, JsonObject>> handler){
		return SqlResult.validResultHandler(new Handler<Either<String, JsonArray>>() {
			@Override
			public void handle(Either<String, JsonArray> event) {
				if (event.isRight()) {
					final JsonArray report = event.right().getValue();
					final String wordQuery = getWordSelect(false) + " WHERE w.id = ? GROUP BY w.id, us.user_name,wur.total,wur.responses,wur.acks ";

					sql.prepared(wordQuery, new JsonArray().add(Sql.parseId(wordId)),
							SqlResult.parseSharedUnique(new Handler<Either<String, JsonObject>>() {
								@Override
								public void handle(Either<String, JsonObject> event) {
									if (event.isRight()) {
										final JsonObject word = event.right().getValue();

										final JsonObject result = new JsonObject();
										result.put("word", word);
										result.put("report", report);

										handler.handle(new Either.Right<String, JsonObject>(result));

									} else {
										handler.handle(event.left());
									}

								}
							}));
				} else {
					handler.handle(new Either.Left<String, JsonObject>(event.left().getValue()));
				}
			}
		}, "responses", "acknowledgments");
	}

	@Override
	public void countUnreadByRecipient(final String userId, final String studentId, final Handler<Either<String, JsonObject>> handler) {

		final String query = "SELECT COUNT(DISTINCT w.id) as unread_words FROM schoolbook.word AS w " +
				"LEFT JOIN schoolbook.word_user_recipient AS wur ON wur.word_id = w.id " +
				"WHERE wur.user_id = ? " +
				"AND NOT EXISTS (SELECT id FROM schoolbook.acknowledgment AS ack WHERE ack.word_id = w.id AND ack.owner = ?)";

		final JsonArray values = new JsonArray();
		values.add(studentId).add(userId);

		sql.prepared(query, values, SqlResult.validUniqueResultHandler(handler));
	}

}