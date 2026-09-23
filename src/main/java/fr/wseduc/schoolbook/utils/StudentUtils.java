package fr.wseduc.schoolbook.utils;

import fr.wseduc.webutils.I18n;
import io.vertx.core.Handler;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import org.entcore.common.user.UserUtils;
import org.entcore.common.user.dto.VisibleIdentityRequest;

import java.util.List;

import static org.entcore.common.user.UserUtils.*;

public final class StudentUtils {

	private static String profile = "Student";
	private static final Logger log = LoggerFactory.getLogger(StudentUtils.class);

	private StudentUtils() {

	}

	public static void findRelative(final EventBus eb, final String userId, final JsonArray studentIds, Handler<JsonArray> handler) {
		findVisibleRelatives(eb, userId, (List<String>) studentIds.getList())
				.onSuccess(handler::handle)
				.onFailure(t -> {
					log.error("Error while researching relatives of visible students ", t);
					handler.handle(new JsonArray());
				});
	}

	public static void findVisibleStudentGroupAndUser(final EventBus eb, final HttpServerRequest request, final String userId, final Handler<JsonObject> handler) {
		final String acceptLanguage = I18n.acceptLanguage(request);
		final VisibleIdentityRequest visibleRequest = new VisibleIdentityRequest()
				.setUserId(userId)
				.setPublicDetails(true)
				.setProfileFilter(profile);

		findVisibleIdentities(eb, visibleRequest)
				.onSuccess( visibles -> {
					final JsonArray groups = new JsonArray();
					final JsonArray users = new JsonArray();
					visibles.forEach( ovisible -> {
						if (!(ovisible instanceof JsonObject)) return;
						final JsonObject visible = (JsonObject) ovisible;
						if (Boolean.TRUE.equals(visible.getBoolean("isUser"))) {
							users.add(new JsonObject()
									.put("id", visible.getString("id"))
									.put("username", visible.getString("displayName"))
									.put("profile", visible.getString("profile")));
						} else {
							final JsonObject group = new JsonObject()
									.put("id", visible.getString("id"))
									.put("name", visible.getString("name"))
									.put("groupDisplayName", visible.getString("groupDisplayName"))
									.put("structureName", visible.getString("structureName"));
							if (group.getString("name") != null) {
								UserUtils.groupDisplayName(group, acceptLanguage);
							}
							groups.add(group);
						}
					});
					handler.handle(new JsonObject().put("groups", groups).put("users", users));
				})
				.onFailure(t -> {
					log.error("Error while researching visible student groups and users ", t);
					handler.handle(new JsonObject().put("groups", new JsonArray()).put("users", new JsonArray()));
				});
	}

}
