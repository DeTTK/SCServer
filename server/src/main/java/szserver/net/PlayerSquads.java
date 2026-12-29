package szserver.net;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

final class PlayerSquads {
    private static final int CAPACITY = 5;
    private static final long INVITE_NANOS = 60_000_000_000L;
    private static final int WAYPOINTS = 20;
    private final Map<UUID, Squad> memberships = new LinkedHashMap<>();
    private final Map<UUID, Invitation> invitations = new LinkedHashMap<>();
    /** Asking player -> the squad and the deadline of the question. */
    private final Map<UUID, Invitation> joins = new LinkedHashMap<>();
    // Grenade areas can preserve the owner's squad across a restart.
    private long nextId=ThreadLocalRandom.current().nextLong(1L<<50);

    record Player(UUID session, String name) {}
    private record Invitation(Squad squad, Player inviter, Player target, long deadline) {}
    record Roster(long id,String leader,List<Player> members,List<String> invited) {}
    record Waypoint(int id,float x,float y,float z,String title,String owner) {}
    private static final class Squad {
        final Map<UUID, Player> players = new LinkedHashMap<>();
        final List<Waypoint> waypoints = new java.util.ArrayList<>();
        int lastWaypoint;
        final long id;
        Squad(long id){this.id=id;}
    }

    void create(Player owner) {
        if (memberships.containsKey(owner.session())) throw new IllegalArgumentException("Вы уже в отряде.");
        join(new Squad(++nextId), owner);
    }

    long invite(Player owner, Player target, long now) {
        if(owner.session().equals(target.session()))throw new IllegalArgumentException("Выберите другого игрока.");
        if(memberships.containsKey(target.session()))throw new IllegalArgumentException("Игрок уже состоит в отряде.");
        var current=invitations.get(target.session());
        Squad squad=memberships.get(owner.session());
        if(current!=null&&now<current.deadline()&&current.squad()!=squad)
            throw new IllegalArgumentException("У игрока уже есть активное приглашение.");
        if(squad==null){create(owner);squad=memberships.get(owner.session());}
        if (!leader(squad).equals(owner.session())) throw new IllegalArgumentException("Приглашать может командир отряда.");
        if (squad.players.size() >= CAPACITY) throw new IllegalArgumentException("В отряде нет свободных мест.");
        if(current!=null&&now<current.deadline())throw new IllegalArgumentException("Приглашение уже отправлено.");
        invitations.put(target.session(), new Invitation(squad, owner, target, now+INVITE_NANOS));
        return squad.id;
    }

    void accept(Player player,long id, long now) {
        if (memberships.containsKey(player.session())) throw new IllegalArgumentException("Вы уже в отряде.");
        Invitation invitation = invitations.get(player.session());
        if (invitation == null || now >= invitation.deadline()
                || invitation.squad().id!=id || memberships.get(invitation.inviter().session()) != invitation.squad()
                || !leader(invitation.squad()).equals(invitation.inviter().session()))
            throw new IllegalArgumentException("Активного приглашения нет.");
        if (invitation.squad().players.size() >= CAPACITY) throw new IllegalArgumentException("В отряде нет свободных мест.");
        join(invitation.squad(), player);
    }

    void leave(Player player) {
        invitations.remove(player.session());
        joins.remove(player.session());
        Squad squad = memberships.remove(player.session());
        if (squad == null) return;
        squad.players.remove(player.session());
        invitations.values().removeIf(invite -> invite.inviter().session().equals(player.session()));
    }

    /** The whole party ends; returns its members. */
    List<Player> dissolve(Player owner) {
        Squad squad = led(owner);
        var all = List.copyOf(squad.players.values());
        invitations.values().removeIf(invite -> invite.squad() == squad);
        joins.values().removeIf(join -> join.squad() == squad);
        for (Player player : all) leave(player);
        return all;
    }

    /** Leader who has to answer the wish of a member to invite the target. */
    Player suggest(Player member, Player target) {
        Squad squad = memberships.get(member.session());
        if (squad == null) throw new IllegalArgumentException("Вы не в отряде.");
        if (memberships.containsKey(target.session())) throw new IllegalArgumentException("Игрок уже состоит в отряде.");
        return squad.players.get(leader(squad));
    }

    /** A player asks to join the party of the target; returns its leader. */
    Player askToJoin(Player player, Player target, long now) {
        if (memberships.containsKey(player.session())) throw new IllegalArgumentException("Вы уже в отряде.");
        Squad squad = memberships.get(target.session());
        if (squad == null) throw new IllegalArgumentException("Отряд уже распущен.");
        if (squad.players.size() >= CAPACITY) throw new IllegalArgumentException("В отряде нет свободных мест.");
        Player leader = squad.players.get(leader(squad));
        joins.put(player.session(), new Invitation(squad, leader, player, now + INVITE_NANOS));
        return leader;
    }

    void answerJoin(Player owner, Player player, boolean accepted, long now) {
        Squad squad = led(owner);
        Invitation join = joins.remove(player.session());
        if (join == null || join.squad() != squad || now >= join.deadline()) throw new IllegalArgumentException("Заявка уже устарела.");
        if (!accepted) return;
        if (memberships.containsKey(player.session())) throw new IllegalArgumentException("Игрок уже состоит в отряде.");
        if (squad.players.size() >= CAPACITY) throw new IllegalArgumentException("В отряде нет свободных мест.");
        join(squad, player);
    }

    void addWaypoint(Player owner, String title, float x, float y, float z) {
        Squad squad = memberships.get(owner.session());
        if (squad == null) throw new IllegalArgumentException("Вы не в отряде.");
        if (squad.waypoints.size() >= WAYPOINTS) squad.waypoints.remove(0);
        squad.waypoints.add(new Waypoint(++squad.lastWaypoint, x, y, z, title, owner.name()));
    }

    void removeWaypoint(Player player, int id) {
        Squad squad = memberships.get(player.session());
        if (squad == null) return;
        boolean lead = leader(squad).equals(player.session());
        squad.waypoints.removeIf(point -> point.id() == id && (lead || point.owner().equals(player.name())));
    }

    List<Waypoint> waypoints(UUID session) {
        Squad squad = memberships.get(session);
        return squad == null ? List.of() : List.copyOf(squad.waypoints);
    }

    List<UUID> members(Player player) {
        Squad squad = memberships.get(player.session());
        return squad == null ? List.of() : List.copyOf(squad.players.keySet());
    }
    Long id(UUID session) {
        Squad squad=memberships.get(session);
        return squad==null?null:squad.id;
    }

    Roster roster(Player player,long now) {
        Squad squad=memberships.get(player.session());
        if(squad==null)return null;
        var invited=invitations.values().stream().filter(invite->invite.squad()==squad&&now<invite.deadline())
            .map(invite->invite.target().name()).toList();
        return new Roster(squad.id,squad.players.get(leader(squad)).name(),List.copyOf(squad.players.values()),invited);
    }

    void kick(Player owner,Player target){
        Squad squad=led(owner);
        if(owner.session().equals(target.session()))throw new IllegalArgumentException("Выберите другого игрока.");
        if(memberships.get(target.session())==squad){leave(target);return;}
        var invitation=invitations.get(target.session());
        if(invitation!=null&&invitation.squad()==squad)invitations.remove(target.session());
    }

    private Squad led(Player owner) {
        Squad squad = memberships.get(owner.session());
        if (squad == null || !leader(squad).equals(owner.session())) throw new IllegalArgumentException("Действие доступно командиру отряда.");
        return squad;
    }

    private static UUID leader(Squad squad) { return squad.players.keySet().iterator().next(); }

    private void join(Squad squad, Player player) {
        invitations.remove(player.session());
        joins.remove(player.session());
        squad.players.put(player.session(), player);
        memberships.put(player.session(), squad);
    }
}
